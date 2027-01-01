package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.WorkloadLiveness;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import java.time.Duration;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.KnownValueRedactor;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.security.SecureTokens;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The ENGINE half of the managed-database tier: the engine vocabulary (image, port, data
 * path, hardening, ready/dump/restore commands) and the operations that run a client
 * INSIDE an already-running engine container -- readiness probe, backup, restore.
 *
 * AIDEV-NOTE: this class no longer owns a lifecycle. Provisioning, status and teardown
 * lowered onto the canonical runtime-resource contract: a
 * database's engine IS an owned {@code hohenheim:database_container} instance driven by
 * {@link DatabaseInstances} through {@code InstanceService}. What used to be
 * {@code provision}/{@code status}/{@code destroy} here was a SECOND, weaker copy of the
 * instance tier's create-start-verify-teardown discipline -- no fence, no host lease, no
 * capacity booking, no reconciler classification -- and it was deleted rather than
 * wrapped. Every method left takes a container HANDLE, because naming the container is
 * the instance tier's job now.
 *
 * @author  Jelle De Loecker
 * @since   0.1.0
 */
public class ManagedDatabase {

    /** How much of a text dump {@link Engine#databaseSwitchIn} reads before it calls the header over. */
    static final long HEADER_SCAN_CHARS = 16L << 20;

    /** How much of one dump line the header scan keeps: a switch statement is short, a data row need not be. */
    private static final int HEADER_LINE_CHARS = 4096;

    /** What {@link Engine#headerVerdict} answers for a line that ends the header; no stripped statement equals it. */
    private static final String HEADER_ENDED = "\n";

    /** A MySQL or MariaDB dump's {@code USE `name`;} statement on a line of its own, from its first column. */
    private static final Pattern MYSQL_USE = Pattern.compile("USE\\s+`(?:[^`]|``)+`\\s*;\\s*",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern MONGO_FAILED_DOCUMENTS = Pattern.compile(
        "\\b[1-9][0-9]*\\s+document(?:\\(s\\)|s)?\\s+failed to restore\\b", Pattern.CASE_INSENSITIVE);

    /** The options every mysqldump of a database runs with: the move's dump and the content fingerprint alike. */
    private static final List<String> MYSQL_DUMP_OPTIONS = List.of(
        // --no-tablespaces: MySQL 8 otherwise needs the global PROCESS privilege, which a per-database app user
        // lacks. --single-transaction: consistent InnoDB dump, no locks.
        "--no-tablespaces", "--single-transaction");

    /**
     * What the content fingerprint's mysqldump adds to {@link #MYSQL_DUMP_OPTIONS}: the rows only, one statement per
     * row in primary key order, without the comments that carry the host and the time.
     *
     * AIDEV-NOTE: rows only, no CREATE TABLE and no trigger: a shared database server of another MySQL version
     * renders the same table in other words, and the fingerprint compares data, as CHECKSUM TABLE did before.
     */
    private static final List<String> MYSQL_FINGERPRINT_OPTIONS = List.of("--skip-comments", "--no-create-info",
        "--skip-triggers", "--skip-extended-insert", "--order-by-primary");

    /**
     * An extension Hohenheim makes in every new database of an engine ({@link Engine#newDatabaseExtensions}).
     *
     * @param name    its name, lower case, as CREATE EXTENSION reads it
     * @param trusted whether a database's own user, no superuser, may create it (its control file's trusted)
     */
    public record ProvidedExtension(@NonNull String name, boolean trusted) {
    }

    /**
     * What an engine takes as its number of connections, and what its memory carries of them.
     *
     * @param own    the number the engine takes by itself, told nothing
     * @param costMb the memory (MB) one connection that works was measured to take
     * @param least  the smallest number the engine starts with
     * @param most   the largest number the engine takes
     */
    public record ConnectionRules(int own, int costMb, int least, int most) {

        /** The memory (MB) up to which an engine keeps its own number. */
        static final int CARRIED_BY_MB = 1024;

        /** @return the number a server of this memory gets when nobody sets one: never below the engine's own */
        public int workedOut(long memoryMb) {
            long above = Math.max(0, memoryMb - CARRIED_BY_MB) / this.costMb;
            return (int) Math.min(this.most, this.own + above);
        }
    }

    /**
     * Supported engines with their stored token, the image a stored row naming none runs, the image a new one stores,
     * port, data path, footprint, and env mapping.
     *
     * AIDEV-NOTE: an image is stored on every database and server made from 2026-12-07 on ({@link #createdImage}); a
     * row stored earlier without one keeps running {@link #imageOf}'s unnamed image, which is FROZEN: it is what such
     * a row has always run, and changing it would start every such database on another major version at its next
     * recreate, which cannot read the files the old one wrote. A new default changes only the created image.
     * AIDEV-NOTE: the token is DECLARED from {@link DatabaseModel}'s constant rather than
     * derived from the enum name, so the stored vocabulary and this table are bound at the
     * source. Resolution goes through {@link #forToken}, never {@code valueOf}: an unknown
     * token must fail closed by name, and a rename of a constant here must not silently
     * stop resolving stored rows.
     */
    public enum Engine {
        MYSQL(DatabaseModel.ENGINE_MYSQL, "mysql:8.0", "mysql:8.0", 3306, "/var/lib/mysql", 1024, 1024),
        POSTGRES(DatabaseModel.ENGINE_POSTGRES, "postgres:17-alpine", "pgvector/pgvector:pg19", 5432, null, 512,
            512),
        MONGO(DatabaseModel.ENGINE_MONGO, "mongo:8.0", "mongo:8.0", 27017, "/data/db", 1280, 512),
        REDIS(DatabaseModel.ENGINE_REDIS, "redis:7-alpine", "redis:7-alpine", 6379, "/data", 512, 512);

        final String token;
        private final String unnamedImage;
        private final String createdImage;
        final int port;
        /** The data folder whatever the image's version; null for an engine whose folder follows its major. Read
         *  through {@link #dataPath} alone. */
        private final @Nullable String fixedDataPath;
        final int ephemeralFootprintMb;
        final int persistentFootprintMb;

        Engine(String token, String unnamedImage, String createdImage, int port, @Nullable String fixedDataPath,
               int ephemeralFootprintMb, int persistentFootprintMb) {
            this.token = token;
            this.unnamedImage = unnamedImage;
            this.createdImage = createdImage;
            this.port = port;
            this.fixedDataPath = fixedDataPath;
            this.ephemeralFootprintMb = ephemeralFootprintMb;
            this.persistentFootprintMb = persistentFootprintMb;
        }

        /** @return the image a stored database or server runs: the one it names, else the frozen unnamed image */
        public @NonNull String imageOf(@Nullable Object named) {
            String image = named == null ? "" : String.valueOf(named).trim();
            return image.isEmpty() ? this.unnamedImage : image;
        }

        /**
         * The image a NEW database or server stores at create: the one asked for, else this engine's current default.
         *
         * AIDEV-NOTE: PostgreSQL's default is the pgvector project's image (Jelle, 2026-12-07: "we always need the
         * pgvector addon"), floating within major 19 as postgres:17-alpine floated within 17; every new database gets
         * the extensions ({@link #newDatabaseExtensions}).
         */
        public @NonNull String createdImage(@Nullable String asked) {
            String image = asked == null ? "" : asked.trim();
            return image.isEmpty() ? this.createdImage : image;
        }

        /**
         * Where the engine keeps its data inside a container of {@code image}: what its data folder mounts at.
         *
         * AIDEV-NOTE: measured 2026-12-07 (docker image inspect): postgres:17-alpine has PGDATA
         * /var/lib/postgresql/data
         * and declares that volume; postgres:19-alpine and pgvector/pgvector:pg19 have PGDATA
         * /var/lib/postgresql/19/docker and declare the volume /var/lib/postgresql (the official images' layout from 18
         * on). Mounted at the old path, a 19 server writes its files into an anonymous volume beside the mount, so the
         * mount follows the image's major. A folder already declared keeps the path it was declared with.
         *
         * AIDEV-NOTE: an image whose major its tag does not say (postgres@sha256:..., mycorp/pg:prod, postgres:latest)
         * answers the path every PostgreSQL ran on before the path followed the image: a row stored with one ran so,
         * and keeps deploying so. A NEW database or server of such an image is refused ({@link #requireDataPathKnown}).
         */
        public @NonNull String dataPath(@NonNull String image) {
            if (this.fixedDataPath != null) {
                return this.fixedDataPath;
            }
            Integer major = postgresMajor(image);
            return major != null && major >= 18 ? "/var/lib/postgresql" : POSTGRES_UNNUMBERED_DATA_PATH;
        }

        /** Where every PostgreSQL kept its data before the path followed the image's major: 17 and older's. */
        private static final String POSTGRES_UNNUMBERED_DATA_PATH = "/var/lib/postgresql/data";

        /**
         * Refuses an image a NEW database or server, or a changed image, cannot be made with: one whose data folder
         * cannot be told from its tag.
         *
         * @throws Violations {@code database_image_major_unknown} for a PostgreSQL image whose tag names no major
         */
        public void requireDataPathKnown(@NonNull String image) {
            boolean known = switch (this) {
                case POSTGRES -> postgresMajor(image) != null;
                case MYSQL, MONGO, REDIS -> true;
            };
            if (!known) {
                throw Violations.ofField(DatabaseModel.IMAGE.getName(), image,
                    HohenheimMicrocopy.VIOLATIONS.of("database_image_major_unknown").withArg("image", image));
            }
        }

        /**
         * The image line of an image: what a database's files are bound to, so a database may move or be pinned only
         * within it. PostgreSQL's is the repository, the major and whether the image is an Alpine (musl) one, so
         * {@code pgvector/pgvector:pg19}, {@code pgvector/pgvector:0.8.7-pg19} and {@code ...:pg19@sha256:...} are one
         * line; any other engine's, and a PostgreSQL image whose major cannot be told, is the image itself.
         *
         * AIDEV-NOTE: musl and glibc sort text differently and run postgres under other ids (70 and 999), so an index
         * built under one is not trusted under the other even on one major. MySQL, MongoDB and Redis do not read files
         * a newer minor series wrote (8.4 to 8.0, 8.2 to 8.0, 7.2 to 7.0), so their line stays the exact image until
         * someone measures what is safe there.
         */
        public @NonNull String lineOf(@NonNull String image) {
            String trimmed = image.trim();
            return switch (this) {
                case POSTGRES -> {
                    Integer major = postgresMajor(trimmed);
                    yield major == null ? trimmed
                        : repositoryOf(trimmed) + ":" + major + (alpine(trimmed) ? "-alpine" : "");
                }
                case MYSQL, MONGO, REDIS -> trimmed;
            };
        }

        /** @return the image's repository without its tag or digest, Docker Hub's default prefixes left out */
        private static @NonNull String repositoryOf(@NonNull String image) {
            String reference = image.toLowerCase(Locale.ROOT);
            int digest = reference.indexOf('@');
            if (digest >= 0) {
                reference = reference.substring(0, digest);
            }
            int colon = reference.lastIndexOf(':');
            if (colon > reference.lastIndexOf('/')) {
                reference = reference.substring(0, colon);
            }
            for (String prefix : List.of("docker.io/library/", "index.docker.io/library/", "docker.io/",
                    "index.docker.io/")) {
                if (reference.startsWith(prefix)) {
                    return reference.substring(prefix.length());
                }
            }
            return reference;
        }

        /** @return whether the image's tag names an Alpine variant */
        private static boolean alpine(@NonNull String image) {
            String reference = image.toLowerCase(Locale.ROOT);
            int digest = reference.indexOf('@');
            if (digest >= 0) {
                reference = reference.substring(0, digest);
            }
            int colon = reference.lastIndexOf(':');
            if (colon < 0 || colon < reference.lastIndexOf('/')) {
                return false;
            }
            for (String part : reference.substring(colon + 1).split("-")) {
                if (part.startsWith("alpine")) {
                    return true;
                }
            }
            return false;
        }

        /**
         * The PostgreSQL major a tag names: its {@code pgNN} part (the pgvector project's {@code pg19},
         * {@code 0.8.7-pg19-trixie}), else its leading number ({@code 17-alpine}, {@code 16.4}, postgis's
         * {@code 16-3.4}).
         *
         * @return the major, or null for an image without a tag, a digest-only one or a tag such as latest
         */
        static @Nullable Integer postgresMajor(@NonNull String image) {
            String reference = image.trim();
            int digest = reference.indexOf('@');
            if (digest >= 0) {
                reference = reference.substring(0, digest);
            }
            int colon = reference.lastIndexOf(':');
            if (colon < 0 || colon < reference.lastIndexOf('/')) {
                return null;
            }
            String tag = reference.substring(colon + 1).toLowerCase(Locale.ROOT);
            for (String part : tag.split("-")) {
                if (PG_MAJOR_PART.matcher(part).matches()) {
                    return Integer.valueOf(part.substring(2));
                }
            }
            Matcher leading = LEADING_MAJOR.matcher(tag);
            return leading.lookingAt() ? Integer.valueOf(leading.group()) : null;
        }

        /** A tag part naming a PostgreSQL major the pgvector project's way. */
        private static final Pattern PG_MAJOR_PART = Pattern.compile("pg[0-9]{1,3}");

        /** The number a tag starts with. */
        private static final Pattern LEADING_MAJOR = Pattern.compile("[0-9]{1,3}");

        /**
         * The extensions every new database of this engine gets where its image offers them, made at create so an
         * app never has to; a record stores them ({@link #storedExtensions}) and its deploys make what it stores.
         *
         * AIDEV-NOTE: measured 2026-12-07 on pgvector/pgvector:pg19 (pgvector 0.8.7): vector is NOT a trusted
         * extension (its control file says no trusted), so a database owner cannot create it ("Must be superuser").
         * It is made and OWNED by the engine's root ({@link #POSTGRES_EXTENSIONS_SCRIPT}); no tenant role is ever made
         * a superuser for it. Measured on a real 19 (pg19b, darkshire): a database's own user, not superuser, makes a
         * vector column, an hnsw and an ivfflat index and a nearest-neighbour query on an extension root owns, and
         * dumps and loads it; what a dump says about the extension itself, which that user cannot do (COMMENT ON,
         * DROP: "must be owner of extension vector"), every load blanks ({@link #loadInput}).
         */
        public @NonNull List<String> newDatabaseExtensions() {
            return switch (this) {
                case POSTGRES -> POSTGRES_EXTENSIONS.stream().map(ProvidedExtension::name).toList();
                case MYSQL, MONGO, REDIS -> List.of();
            };
        }

        /** @return what a new record stores as the extensions its database is made with ({@link #extensionsOf}) */
        public @NonNull String storedExtensions() {
            return String.join(" ", this.newDatabaseExtensions());
        }

        /**
         * The extensions Hohenheim makes in a record's database: the ones it stores, else the ones every database of
         * this engine was made with before records stored them.
         *
         * AIDEV-NOTE: the unstored list is FROZEN, as {@link #imageOf}'s unnamed image is: a database that exists is
         * never given an extension it was not made with (pg_trgm, added 2026-12-07, is offered by postgres:17-alpine,
         * so an unfrozen list would add it to every existing 17 database at its next deploy). A stored name Hohenheim
         * does not provide is never made.
         *
         * @param stored the record's stored list, space-separated, null for a record stored before the list was
         */
        public @NonNull List<String> extensionsOf(@Nullable String stored) {
            if (stored == null) {
                return switch (this) {
                    case POSTGRES -> UNSTORED_POSTGRES_EXTENSIONS;
                    case MYSQL, MONGO, REDIS -> List.of();
                };
            }
            List<String> provided = this.newDatabaseExtensions();
            List<String> made = new ArrayList<>();
            for (String name : stored.trim().split("\\s+")) {
                if (provided.contains(name) && !made.contains(name)) {
                    made.add(name);
                }
            }
            return List.copyOf(made);
        }

        /**
         * The command making {@code extensions} in one database where the image offers them and the database lacks
         * them, run as and owned by the engine's root; it exits {@link #EXTENSIONS_UNASKED_EXIT} when the engine could
         * not be asked which it offers.
         *
         * @param extensions the database's own ({@link #extensionsOf})
         * @return the command, or null for an engine or a database that makes none
         */
        public @Nullable List<String> extensionsCommand(@NonNull String rootUser, @NonNull String database,
                                                        @NonNull List<String> extensions) {
            return switch (this) {
                case POSTGRES -> {
                    if (extensions.isEmpty()) {
                        yield null;
                    }
                    List<String> command = new ArrayList<>(List.of("sh", "-c", POSTGRES_EXTENSIONS_SCRIPT,
                        "hohenheim-extensions", rootUser, database));
                    command.addAll(extensions);
                    yield List.copyOf(command);
                }
                case MYSQL, MONGO, REDIS -> null;
            };
        }

        /**
         * A dump as this engine's load reads it: for PostgreSQL every statement about an extension Hohenheim itself
         * makes ({@link #newDatabaseExtensions}) blanked ({@link PsqlInputScan#blanking}), the same number of bytes,
         * but for a trusted one's CREATE EXTENSION IF NOT EXISTS, which runs.
         *
         * AIDEV-NOTE: measured 2026-12-07 on pgvector/pgvector:pg19 as a database's own user: CREATE EXTENSION IF NOT
         * EXISTS vector passes on a database that has it, while COMMENT ON EXTENSION and DROP EXTENSION fail ("must be
         * owner of extension vector"); pg_trgm the same ("must be owner of extension pg_trgm"). pg_dump 17 and on
         * writes no statement about an untrusted one with --exclude-extension (dumpCommand); pg_dump 16 and older,
         * and a dump made elsewhere, write CREATE and COMMENT, and DROP as well with --clean. A database made before
         * pg_trgm was provided lacks it, unless its own user made it: a dump's CREATE EXTENSION IF NOT EXISTS pg_trgm
         * runs, so its own user makes it there (trusted, measured on postgres:17-alpine and pgvector/pgvector:pg19)
         * and it is a notice where the root made it.
         */
        public @NonNull InputStream loadInput(@NonNull InputStream dump) {
            return switch (this) {
                case POSTGRES -> PsqlInputScan.blanking(dump, POSTGRES_EXTENSIONS);
                case MYSQL, MONGO, REDIS -> dump;
            };
        }

        /**
         * THE token-to-engine lookup.
         *
         * @return the engine storing this exact token, or null when no engine does
         */
        public static @Nullable Engine forToken(@Nullable String token) {
            return BlastCollection.first(values(), engine -> engine.token.equals(token));
        }

        /**
         * This engine's DECLARED memory footprint (MB) for the PERSISTENCE SHAPE it runs
         * in: both what the capacity ledger books and, because an engine states no reservation
         * (charge == cap), the cgroup
         * ceiling the daemon applies when the operator declares no
         * {@code memory_limit_mb}. The shape is the same stored fact that decides the
         * data directory's mode ({@link DatabaseContainerKind#isEphemeral}), so the
         * number booked and the volume mounted can never disagree.
         *
         * Re-measured 2026-08-07 through the product's own funnel, reading the engine
         * cgroup's {@code memory.peak} at several caps each: redis 18 MiB, postgres
         * 117 MiB, mysql 596 MiB, mongo 835 MiB. Each declared footprint leaves its
         * engine at least a fifth of it spare at that peak, which is what
         * {@code EngineMemoryCeilingTest} pins per engine.
         *
         * AIDEV-NOTE: THE RULE these numbers follow, and the mistake that produced the
         * previous ones. A peak read at a cap the workload is PINNED AGAINST is not a
         * peak -- it IS the cap. The 768 MB this table declared for mysql and mongo came
         * from peaks measured at 512, where both were clipped, so the numbers it recorded
         * (620 and 531 MiB) were too low and 768 was still marginal: mongo really wants
         * 835 MiB and ran flush against 768, which is the ECONNREFUSED flake all over
         * again. The peak is bounded, not cap-following -- mongo measured the same 835 MiB
         * at a 1024 cap and at a 1280 cap -- so the headroom rule terminates rather than
         * chasing the ceiling upwards. A measured peak can PROVE a cap is too small; it can
         * never justify LOWERING a cap that must also survive QUERY load, which no startup
         * measurement observes, so redis (18 MiB) and postgres (117 MiB) keep their 512.
         * These are measurements with a date, not assumptions; an operator who knows better
         * has the {@code memory_limit_mb} setting as the escape hatch.
         *
         * AIDEV-NOTE: the ephemeral (tmpfs) shape is what the 2026-08-07 numbers cover,
         * and its data directory is charged to the SAME cgroup -- ~300 MiB of mongo's 835
         * is the tmpfs itself. So is the readiness probe: {@code awaitReady} execs a
         * client at 2 Hz INSIDE the container, and a mongosh is a Node process. A
         * persistent database keeps its data in page cache the kernel can drop, so
         * booking the ephemeral shape was the conservative direction while ONE number had
         * to cover both.
         *
         * AIDEV-NOTE: 2026-09-01, the persistent column. Measured on production robbedoes
         * across all SEVEN persistent (volume-backed) mongos: 112-513 MiB anonymous each,
         * with WiredTiger's cache floored at 256 MiB whatever the cap says -- its formula
         * is max(0.5 * (cap - 1 GiB), 256 MiB), which floors for every cap below 1.5 GiB,
         * so raising the cap between 512 and 1280 buys the engine nothing at all. The
         * 1280 that column declared came from an EPHEMERAL measurement (~300 MiB of it
         * the tmpfs, which a volume-backed database does not have) and operators had
         * hand-declared 512 on five of the seven, which is the shape of a default that is
         * wrong. Persistent mongo therefore books 512 like postgres and redis; the
         * ephemeral column keeps its 1280 because the tmpfs is still charged there. The
         * OTHER three engines keep one number for both shapes: nothing has measured their
         * persistent peak, and the rule below forbids LOWERING a cap on anything less.
         *
         * AIDEV-NOTE: a persistent MongoDB made from 2026-12-07 on stores {@link #MONGO_RESTORE_MEMORY_MB} as its own
         * limit at create, measured by restores; this column stays what every stored one without a limit books.
         *
         * AIDEV-NOTE: 2026-12-07, PostgreSQL 19 (pgvector/pgvector:pg19) at a 512 cap on daystrom, read from the
         * container's cgroup: idle 67 MiB (peak 81). Through pgbench -i -s 10, 8 clients for 30 s (7900 tps) and an
         * hnsw index over 20000 vectors of 256, the cgroup's charge reached the 512 cap, and what filled it was page
         * cache the kernel reclaims: anonymous memory stayed under 6 MiB and no OOM kill happened. By the rule below
         * that charge is the cap, not a peak, so it neither proves 512 too small nor justifies less; 512 stands.
         *
         * AIDEV-NOTE (unchanged, and it governs both columns): a peak read at a cap the
         * workload is PINNED AGAINST is not a peak -- it IS the cap. A measured peak can
         * PROVE a cap is too small; it can never justify lowering a cap that must also
         * survive QUERY load, which no startup measurement observes.
         *
         * @param ephemeral whether the data directory is a tmpfs charged to this cgroup
         */
        public int footprintMb(boolean ephemeral) {
            return ephemeral ? this.ephemeralFootprintMb : this.persistentFootprintMb;
        }

        /**
         * The memory limit (MB) a persistent MongoDB made from 2026-12-07 on stores at create, and what a restore of a
         * sizable dump needs ({@link #restoreMemoryNeedMb}).
         *
         * AIDEV-NOTE: 2026-12-07, measured by RESTORES: the Kumulus rehearsal's restore of mimir (2.3 GB, 2.26M
         * documents) was OOM-killed at 512 and passed at 4096. Measured with mongorestore inside the engine's own
         * container, as Hohenheim restores, reading the cgroup's anonymous memory: mongo:8.0 on darkshire, a 2.28 GB
         * archive was killed at 512 and 768 and peaked at 938 MiB at 1024 (a 6.84 GB one at 1000 MiB of 1024, 1035 MiB
         * of 1280 and 1074 MiB of 1536), a 502 MB one with an index was killed at 512, a 139 MB one without peaked at
         * 328 MiB; mongo:4.4 on daystrom, the same 2.29 GB shape was killed at 512 and 768 and peaked at 823 MiB at
         * 1024 and 825 MiB at 1280. The peak is bounded by the WiredTiger cache floor (the same 256 MiB at every cap
         * below 1.5 GiB), an index build's 200 MB and mongorestore's buffers, not by the archive: 1536 leaves a fifth
         * spare over the largest peak.
         *
         * AIDEV-NOTE: STORED at create ({@link #createdLimits}), never raised in the persistent footprint column: a
         * stored MongoDB that names no limit keeps booking the column's 512 it always booked, since raising the column
         * would rebook every live one at its next deploy unasked (an overbooked host, or a deploy refused for room).
         * An existing one gets 1536 only when an operator sets it, which a restore's refusal tells them to.
         */
        static final int MONGO_RESTORE_MEMORY_MB = 1536;

        /** The archive size past which a MongoDB restore was measured to need more than a 512 MB engine has. */
        static final long MONGO_RESTORE_JUDGED_FROM_BYTES = 128L << 20;

        /**
         * The ceilings a NEW persistent database or database server of this engine stores at create: those given, with
         * this engine's created memory limit where none is given.
         *
         * AIDEV-NOTE: only a create calls this; a carried (moved) record keeps what it had (see
         * {@link #MONGO_RESTORE_MEMORY_MB}). An ephemeral one keeps its tmpfs footprint, which no restore was measured on.
         */
        public @NonNull ResourceLimits createdLimits(@NonNull ResourceLimits given, boolean ephemeral) {
            Integer created = switch (this) {
                case MONGO -> MONGO_RESTORE_MEMORY_MB;
                case POSTGRES, MYSQL, REDIS -> null;
            };
            return created == null || ephemeral || given.memoryMb() != null ? given
                : new ResourceLimits(created, given.cpus(), given.reservedMb(), given.swapMb(), given.processes(),
                    given.shmMb());
        }

        /**
         * The memory (MB) the engine serving a database needs to restore a dump of {@code dumpBytes} into it, judged
         * before the restore takes its pre-restore dump.
         *
         * AIDEV-NOTE: only MongoDB is measured (see {@link #MONGO_RESTORE_MEMORY_MB}): a restore of more than 128 MiB
         * needs that, one under it ran within 512. The other engines' clients have never been measured failing a
         * restore for memory, so they answer null: nothing judged, the load's own failure says it.
         *
         * @return the cap it needs, or null where nothing is judged
         */
        public @Nullable Integer restoreMemoryNeedMb(long dumpBytes) {
            return switch (this) {
                case MONGO -> dumpBytes > MONGO_RESTORE_JUDGED_FROM_BYTES ? MONGO_RESTORE_MEMORY_MB : null;
                case POSTGRES, MYSQL, REDIS -> null;
            };
        }

        /**
         * The largest footprint any engine declares in EITHER shape: what an UNRECOGNISED
         * engine books, where the shape is as unknown as the engine.
         */
        public static int maxFootprintMb() {
            int max = 0;
            for (Engine engine : values()) {
                max = Math.max(max, Math.max(engine.ephemeralFootprintMb,
                    engine.persistentFootprintMb));
            }
            return max;
        }

        /**
         * The DECLARED footprint of ONE engine serving MANY logical databases
         * ({@link DatabaseModel#PLACEMENT_SHARED}).
         *
         * AIDEV-NOTE: 1024 for every sharing engine, and UNMEASURED for a multi-database
         * load -- the number is chosen, not observed, and the docblock says so. Mongo:
         * WiredTiger's cache is max(0.5 * (cap - 1 GiB), 256 MiB), so below a 1.5 GiB cap
         * every cap buys the same 256 MiB floor and 1024 is the first cap that leaves the
         * process itself room beside it. MySQL: its own persistent default is already
         * 1024. Postgres: 512 was measured for ONE database at 117 MiB; shared_buffers
         * defaults to 128 MB regardless of the number of databases, so 1024 is
         * headroom, not need. An operator resizes the engine row when a measurement says
         * otherwise; the rule that a cap is never LOWERED below a measured peak applies
         * here the moment one exists.
         *
         * @throws UnsupportedOperationException for an engine that cannot share
         */
        public int sharedFootprintMb() {
            if (!supportsLogicalDatabases()) {
                throw new UnsupportedOperationException(this + " has no shared shape");
            }
            return 1024;
        }

        /**
         * Whether this engine has a real per-database namespace with per-database
         * credentials, so one running process can host many managed databases.
         *
         * AIDEV-NOTE: Redis is the deliberate NO. Its numbered "databases" share one
         * password and one ACL model over one keyspace; a second tenant on the same
         * process would be a shared credential, which is the thing a managed database
         * exists to avoid.
         */
        public boolean supportsLogicalDatabases() {
            return switch (this) {
                case POSTGRES, MYSQL, MONGO -> true;
                case REDIS -> false;
            };
        }

        /**
         * Whether this engine's credential belongs to a named user, which a password change spells into SQL or
         * JavaScript ({@link #rotateOwnCommand}); redis has only one password and no user.
         */
        public boolean credentialNamesUser() {
            return switch (this) {
                case POSTGRES, MYSQL, MONGO -> true;
                case REDIS -> false;
            };
        }

        /**
         * The database the engine's OWN init creates and the readiness probe dials when
         * the container is a shared engine rather than one record's: a name that exists
         * on every fresh engine of this kind.
         */
        public String rootDatabase(String rootUser) {
            return switch (this) {
                case POSTGRES -> rootUser;   // POSTGRES_DB defaults to the user's name
                case MYSQL -> "mysql";
                case MONGO -> "admin";
                case REDIS -> "0";
            };
        }

        /** The lowercase token this engine is stored as ({@link DatabaseModel#ENGINE}). */
        public String token() {
            return this.token;
        }

        /** The engine's own port INSIDE the container. */
        public int port() {
            return this.port;
        }

        /**
         * This engine's DECLARED container isolation profile.
         *
         * AIDEV-NOTE: measured against the real daemon, not assumed -- every one of the
         * four engine images chowns its data directory and drops root to a service user
         * at entrypoint, and every one of them refuses to start under STRICT. A new
         * engine declares its own value here; it never gets one by resembling another.
         */
        public ContainerHardening.Profile hardening() {
            return switch (this) {
                case POSTGRES, MYSQL, REDIS, MONGO -> ContainerHardening.SERVICE;
            };
        }

        /**
         * The NON-SECRET half of the engine's initialization environment: what may live
         * in the instance settings JSON in the clear.
         */
        public @NonNull Map<String, String> env(@Nullable String user, @Nullable String database) {
            String safeUser = user == null ? "" : user;
            String safeDatabase = database == null ? "" : database;
            Map<String, String> env = new LinkedHashMap<>();
            switch (this) {
                case POSTGRES -> {
                    env.put("POSTGRES_USER", safeUser);
                    env.put("POSTGRES_DB", safeDatabase);
                }
                case MYSQL -> {
                    env.put("MYSQL_DATABASE", safeDatabase);
                    // The image refuses MYSQL_USER=root ("cannot be used for the root
                    // user"); a shared engine's root IS root and rides MYSQL_ROOT_PASSWORD.
                    if (!MYSQL_ROOT.equals(safeUser)) {
                        env.put("MYSQL_USER", safeUser);
                    }
                }
                case MONGO -> {
                    env.put("MONGO_INITDB_ROOT_USERNAME", safeUser);
                    env.put("MONGO_INITDB_DATABASE", safeDatabase);
                }
                case REDIS -> {
                    // redis takes its password through containerCommand()
                }
            }
            return env;
        }

        /**
         * The PASSWORD-BEARING half of the engine's environment, written to the instance
         * through the encrypted secret-variable lane and merged into the container
         * environment at deploy -- never into the settings JSON.
         *
         * AIDEV-NOTE: Redis declares {@code REDIS_PASSWORD} even though the engine
         * ignores that variable: {@link #containerCommand()} reads it from the container's
         * own environment and hands it to the server as a configuration file, never as an
         * argument. The key is deliberately NOT
         * {@code REDISCLI_AUTH} -- an ambient auth variable would make a bare
         * {@code redis-cli ping} inside the container succeed and turn every
         * authentication negative control vacuous.
         */
        public @NonNull Map<String, String> secretEnv(@NonNull String password) {
            return secretEnv(null, password);
        }

        /** {@link #secretEnv(String)} for a named user; only MySQL's root reads the name. */
        public @NonNull Map<String, String> secretEnv(@Nullable String user, @NonNull String password) {
            Map<String, String> env = new LinkedHashMap<>();
            switch (this) {
                case POSTGRES -> env.put("POSTGRES_PASSWORD", password);
                case MYSQL -> {
                    env.put("MYSQL_ROOT_PASSWORD", password);
                    if (!MYSQL_ROOT.equals(user)) {
                        env.put("MYSQL_PASSWORD", password);
                    }
                }
                case MONGO -> env.put("MONGO_INITDB_ROOT_PASSWORD", password);
                case REDIS -> env.put(REDIS_PASSWORD, password);
            }
            return env;
        }

        /** The variable the redis container command reads its password from ({@link #containerCommand}). */
        static final String REDIS_PASSWORD = "REDIS_PASSWORD";

        /**
         * THE test of a password an engine may start or be dialled with: present and not only whitespace. Redis's start
         * script holds the same rule ({@link #REDIS_START_SCRIPT}), since {@code requirepass} of blanks admits a client
         * typing them and an empty one admits everyone.
         */
        public static boolean isUsablePassword(@Nullable String password) {
            return password != null && !password.isBlank();
        }

        /**
         * The container command, or null to keep the image's own.
         *
         * AIDEV-NOTE: redis reads its password from no environment variable, and {@code --requirepass} on the command
         * line put it in the container's Cmd (docker inspect) and in every process table of the host. The command is a
         * shell that reads {@link #REDIS_PASSWORD} from the container's own environment and hands {@code redis-server}
         * its configuration as a file ({@link #REDIS_START_SCRIPT}), through the image's entrypoint where the image has
         * one, so the server still drops to the redis user. Every create and every start of the container runs it
         * again from the environment the container was created with: the instance's stored one.
         */
        public @Nullable List<String> containerCommand() {
            return this == REDIS ? List.of("sh", "-c", REDIS_START_SCRIPT, "hohenheim-redis") : null;
        }

        /**
         * What a shared server of this engine takes as its number of connections.
         *
         * AIDEV-NOTE: measured 2026-12-30 with every connection running a heavy query at once in a 1 GiB container:
         * postgres:17-alpine held 150 at 2.5 MB each (peak 2.9), pgvector pg19 100 at 5.6 MB, mysql:8.0 150 at 4.2 MB
         * over a base of 355 MB, mariadb:11 50 at 13.4 MB (out of memory at 100). So none carries more than its own
         * number in 1 GiB, and MariaDB not even that: its own number stays all the same, as a lower one would refuse
         * apps that work today. PostgreSQL's cost is the dearer image's, as either may run.
         *
         * AIDEV-NOTE: PostgreSQL refuses to start unless the number is above the 3 it keeps for administrators, and
         * before 12 also above max_wal_senders (10).
         *
         * @param image the image the server runs, which tells a MariaDB from a MySQL
         * @return null for an engine whose number Hohenheim does not set
         */
        public @Nullable ConnectionRules connectionRules(@NonNull String image) {
            return switch (this) {
                case POSTGRES -> {
                    Integer major = postgresMajor(image);
                    yield new ConnectionRules(100, 6, major != null && major >= 12 ? 4 : 14, 262_143);
                }
                case MYSQL -> repositoryOf(image).contains("mariadb") ? new ConnectionRules(151, 14, 10, 100_000)
                    : new ConnectionRules(151, 5, 1, 100_000);
                case MONGO, REDIS -> null;
            };
        }

        /** The arguments the image's entrypoint hands its server, so it takes this many connections. */
        @NonNull List<String> connectionLimitCommand(int connections) {
            return switch (this) {
                case POSTGRES -> List.of("-c", "max_connections=" + connections);
                case MYSQL -> List.of("--max-connections=" + connections);
                case MONGO, REDIS -> throw new UnsupportedOperationException(this + " takes no number of connections");
            };
        }

        /**
         * Whether Hohenheim sets how much memory a shared server of this engine keeps its data in.
         *
         * AIDEV-NOTE: PostgreSQL alone. It takes 128 MB whatever its memory. MySQL takes 128 MB too, yet at its usual
         * 1 GiB its base and 151 working connections were measured at 985 MB ({@link #connectionRules}), so a quarter
         * of that memory does not fit beside them and the same rule would stop such a server.
         */
        public boolean takesCache() {
            return switch (this) {
                case POSTGRES -> true;
                case MYSQL, MONGO, REDIS -> false;
            };
        }

        /** The arguments the image's entrypoint hands its server, so it keeps this much (MB) of its data in memory. */
        @NonNull List<String> cacheCommand(int cacheMb, int memoryMb) {
            return switch (this) {
                // What it may expect to find cached, its own and the machine's together: three quarters, the usual
                // share beside a quarter of its own. It reserves nothing, it only weighs reading by an index.
                case POSTGRES -> List.of("-c", "shared_buffers=" + cacheMb + "MB", "-c",
                    "effective_cache_size=" + Math.max(cacheMb, memoryMb * 3L / 4) + "MB");
                case MYSQL, MONGO, REDIS -> throw new UnsupportedOperationException(this + " is told no cache");
            };
        }

        /**
         * The tool + args that dump this engine to stdout as text (SQL).
         *
         * AIDEV-NOTE: pg_dump runs with --no-owner --no-acl. A managed database's objects
         * belong to exactly ONE role (the record's user), and roles are engine-global, so an
         * owner or GRANT line naming a role is only correct on the engine it came from. A
         * dump restored onto a shared engine whose user had to be renamed used to hand every
         * object to ANOTHER record's role while the move reported success. The restore
         * decides the owner instead ({@link #restoreFromStdinCommand}'s role).
         *
         * AIDEV-NOTE: --clean --if-exists makes a dump restorable IN PLACE: each object is dropped (when present)
         * before it is created, as mysqldump's default DROP TABLE IF EXISTS and mongorestore's --drop already do. Into
         * an empty database the drops are no-ops. An object created after the dump was taken is not in it and stays.
         *
         * AIDEV-NOTE: the extensions Hohenheim makes in every database that no load's own user can make
         * ({@link ProvidedExtension#trusted} false) are left out
         * where this pg_dump can (--exclude-extension, pg_dump 17 and on, measured: postgres:16-alpine's pg_dump has
         * no such option, postgres:17-alpine's and pgvector/pgvector:pg19's have). A pg_dump 16 or older still writes
         * DROP EXTENSION IF EXISTS, CREATE EXTENSION IF NOT EXISTS and COMMENT ON EXTENSION for them; every load blanks
         * those statements ({@link #loadInput}), so either dump loads into a database that has the extension already.
         * A trusted one stays in the dump: its CREATE EXTENSION IF NOT EXISTS makes it in a database made without it.
         */
        public List<String> dumpCommand(String user, String database) {
            return switch (this) {
                case POSTGRES -> {
                    List<String> command = new ArrayList<>(List.of("sh", "-c", POSTGRES_DUMP_SCRIPT, "hohenheim-dump",
                        user, database));
                    for (ProvidedExtension each : POSTGRES_EXTENSIONS) {
                        if (!each.trusted()) {
                            command.add(each.name());
                        }
                    }
                    yield List.copyOf(command);
                }
                case MYSQL -> {
                    List<String> command = new ArrayList<>(List.of("sh", "-c", MYSQL_DUMP_SCRIPT, "hohenheim-dump"));
                    command.addAll(MYSQL_DUMP_OPTIONS);
                    command.addAll(List.of("-u", user, database));
                    yield List.copyOf(command);
                }
                case REDIS, MONGO -> throw new UnsupportedOperationException(
                    this + " has no text dump; use backupToFile for its binary dump");
            };
        }

        /** Env for {@link #dumpCommand}/{@link #restoreFromStdinCommand} so the password never
         *  appears in argv or captured stdout. */
        List<String> dumpEnv(String password) {
            return switch (this) {
                case POSTGRES -> List.of("PGPASSWORD=" + password);
                case MYSQL -> List.of("MYSQL_PWD=" + password);
                case REDIS -> List.of();
                case MONGO -> List.of(DUMP_PASSWORD + "=" + password);
            };
        }

        /** The env var the mongo dump and restore scripts read the password from. */
        static final String DUMP_PASSWORD = "HOHENHEIM_DUMP_PASSWORD";

        /**
         * The shell fragment writing {@code $d/auth.yaml}, a mongo-tools {@code --config}
         * file carrying the password from {@link #DUMP_PASSWORD}; {@code $d} names a private
         * (0700) directory the surrounding script owns.
         *
         * AIDEV-NOTE: {@code --password} on the command line is readable by every process
         * in the container through /proc/PID/cmdline for as long as the dump runs, which is
         * exactly what the env lane exists to avoid. The YAML value is single-quoted, where
         * the only escape is a doubled quote.
         */
        static final String MONGO_AUTH_FILE = "umask 077;"
            + " pw=$(printf '%s' \"$" + DUMP_PASSWORD + "\" | sed \"s/'/''/g\");"
            + " printf \"password: '%s'\\n\" \"$pw\" > \"$d/auth.yaml\";";

        /**
         * The shell fragment making {@code $d} a private (0700) directory that is removed when the script ends: by its
         * own exit, a failure included, or by a hangup, an interrupt or a termination.
         *
         * AIDEV-NOTE: an EXIT trap alone does not run when a signal kills the shell, which left the directory and the
         * password file in it behind in the engine container's /tmp. Each signal's trap exits instead, and that exit
         * runs the EXIT trap.
         */
        static final String PRIVATE_DIRECTORY = "d=$(mktemp -d) || exit 1; trap 'rm -rf \"$d\"' EXIT;"
            + " trap 'exit 129' HUP; trap 'exit 130' INT; trap 'exit 143' TERM;";

        /**
         * The redis container's {@code sh -c} body: the password in {@link #REDIS_PASSWORD}, written as a quoted
         * config value (a backslash and a double quote escaped, the config grammar's only two) into a 0600 config
         * file, which {@code redis-server} reads as {@code /dev/stdin}.
         *
         * AIDEV-NOTE: {@code redis-server -} (config on stdin) broke on redis 6: the official entrypoint rewrites
         * {@code redis-server ARGS} to {@code redis-server [config file] --protected-mode no ARGS} unless its second
         * argument is a REGULAR file naming {@code protected-mode}, and redis before 7 takes {@code -} only as its
         * first argument. So the file names {@code protected-mode no} itself (what the entrypoint would have added),
         * is opened as the shell's stdin and unlinked, its private directory with it, BEFORE the exec: the server and
         * the entrypoint's check both reopen the deleted file through {@code /dev/stdin}, a regular file, and no path
         * to it exists while the server runs. It belongs to the redis user where the entrypoint will drop to it,
         * because a reopen checks the file's mode. DedicatedDatabasePasswordLiveTest proves it on redis 6 and 7.
         *
         * AIDEV-NOTE: an empty, whitespace-only or missing password FAILS the start ({@link #isUsablePassword}):
         * {@code requirepass ""} is a redis that answers everyone, so the script exits before any file is written or
         * the server is started.
         */
        static final String REDIS_START_SCRIPT = "umask 077; " + PRIVATE_DIRECTORY + "\n"
            + "case \"$" + REDIS_PASSWORD + "\" in *[![:space:]]*) ;; *) echo 'hohenheim: no redis password in the"
            + " environment' >&2; exit 1 ;; esac\n"
            + "pw=$(printf '%s' \"$" + REDIS_PASSWORD + "\" | sed 's/[\\\\\"]/\\\\&/g') || exit 1\n"
            + "printf 'protected-mode no\\nrequirepass \"%s\"\\n' \"$pw\" > \"$d/redis.conf\" || exit 1\n"
            + "if command -v docker-entrypoint.sh >/dev/null 2>&1; then set -- docker-entrypoint.sh; else set --; fi\n"
            + "if [ \"$(id -u)\" = 0 ] && id redis >/dev/null 2>&1; then chown redis \"$d/redis.conf\" || exit 1; fi\n"
            + "exec < \"$d/redis.conf\" || exit 1\n"
            + "rm -rf \"$d\" || exit 1\n"
            + "exec \"$@\" redis-server /dev/stdin";

        /**
         * The command dumping one Mongo database as an archive on STDOUT: sh -c body, $1 the private directory (already
         * created) holding only the credentials file, $2 user, $3 database; the password via {@link #dumpEnv}.
         *
         * AIDEV-NOTE: the archive streams out (backupToFile), never into the container: written under /tmp first, a
         * dump needed twice its size on the host's disk, and on Robbedoes (2026-10-30) a 5 GB one filled the disk and
         * took the shared engine down with it.
         *
         * AIDEV-NOTE: no {@code --gzip}: the one compression of every engine's stored dump is DumpForm's deflate on the
         * stream (the HDB2 artifact), so a stored archive restores as every other does and a plain download stays the
         * archive mongorestore reads without flags. Gzip here as well would compress twice; gzip here alone would make
         * the artifact's form depend on the engine and on when it was written.
         */
        List<String> mongoDumpCommand(String directory, String user, String database) {
            return List.of("sh", "-c", "set -e; d=\"$1\"; " + MONGO_AUTH_FILE
                + " exec mongodump --config=\"$d/auth.yaml\" --username \"$2\""
                + " --authenticationDatabase admin --db \"$3\" --archive",
                "hohenheim-dump", directory, user, database);
        }

        /** File extension for this engine's dump artifact. */
        String dumpExtension() {
            return switch (this) {
                case POSTGRES, MYSQL -> "sql";
                case REDIS -> "rdb";
                case MONGO -> "archive";
            };
        }

        /** MIME type of this engine's dump artifact. */
        public String dumpContentType() {
            return switch (this) {
                case POSTGRES, MYSQL -> "application/sql";
                case REDIS, MONGO -> "application/octet-stream";
            };
        }

        /**
         * The client that loads a dump arriving on STDIN, handed EXACTLY {@code bytes}
         * bytes: the exec pipe has no half-close, so {@code head -c} is what gives the
         * client its EOF and lets it exit. User, database and owner role travel as
         * positional arguments (never interpolated into the body); the password rides
         * {@link #restoreEnv}. Consumed by {@code DockerClient.execWithStdin}. {@code bytes}
         * counts the dump and its {@link #restoreTrailer}.
         *
         * AIDEV-NOTE: {@code ownerRole} is how a restore run with the engine's ROOT
         * credentials still leaves every object owned by the record's own role: Postgres
         * restores under {@code SET ROLE}, so what the dump creates belongs to that role
         * (dumps carry no owner lines, see {@link #dumpCommand}). Null restores as the
         * connecting user, which is right for a dedicated engine whose root IS the
         * record's user. MySQL has no object owner and Mongo's archive restore is
         * namespace-scoped, so both ignore it.
         *
         * AIDEV-NOTE: a Mongo archive loads under the database name IT carries, so the one database it holds
         * ({@code archived}, read by {@link #archivedDatabases}) is mapped onto this one. Restricted to this
         * database's own name instead, an archive made of a database called anything else restored nothing and
         * mongorestore still exited 0 (measured 2026-12-04): a dump made elsewhere could not be loaded at all.
         *
         * @param ownerRole the role that must own what the restore creates, or null
         * @param archived  the one database a binary archive holds, null when it names none; text dumps name none
         * @throws UnsupportedOperationException for redis, whose restore is an RDB swap
         * @throws IllegalArgumentException when the role fails {@link #isLogicalIdentifier}
         */
        public List<String> restoreFromStdinCommand(String user, String database, long bytes,
                                                    @Nullable String ownerRole, @Nullable String archived) {
            if (ownerRole != null && !isLogicalIdentifier(ownerRole)) {
                throw new IllegalArgumentException("Not a restorable owner role: '" + ownerRole + "'");
            }
            String body = switch (this) {
                // ON_ERROR_STOP makes a failed statement abort with non-zero. The load runs in ONE transaction opened
                // here and committed only by the trailer after the dump's last byte (restoreTrailer), so a failure, and
                // an input cut short (a feed that failed, a controller gone), rolls the --clean drops back too
                // (FailedLoad.ROLLED_BACK). Never --single-transaction: psql COMMITs at the end of its input, so a
                // cut-short load was committed (measured on daystrom 2026-12-06). SET ROLE goes on the same session.
                case POSTGRES -> "{ printf 'BEGIN;\\n'; if [ -n \"$4\" ]; then printf 'SET ROLE \"%s\";\\n' \"$4\"; fi;"
                    + " head -c \"$1\"; } | psql -v ON_ERROR_STOP=1 -U \"$2\" -d \"$3\"";
                case MYSQL -> MYSQL_PROGRAMS + "head -c \"$1\" | \"$client\" -u \"$2\" \"$3\"";
                // --drop replaces existing collections. The archive carries its own db name ($5, this database's
                // when the archive names none): --nsInclude keeps the load to that one database whatever else an
                // uploaded archive may carry, and --nsFrom/--nsTo land it in THIS database, so a restore on a SHARED
                // engine stays inside it. A bare --archive reads stdin. The password reaches mongorestore through a
                // --config file in a private directory removed on exit or on a signal, never through its argv.
                case MONGO -> "set -e; " + PRIVATE_DIRECTORY + " "
                    + MONGO_AUTH_FILE
                    + " from=\"${5:-$3}\";"
                    + " head -c \"$1\" | mongorestore --config=\"$d/auth.yaml\" --username \"$2\""
                    + " --authenticationDatabase admin --stopOnError --drop --nsInclude=\"$from.*\""
                    + " --nsFrom=\"$from.*\" --nsTo=\"$3.*\" --archive";
                case REDIS -> throw new UnsupportedOperationException(
                    "redis restore goes through restoreFromFile (RDB swap + restart), not a client command");
            };
            return List.of("sh", "-c", body, "hohenheim-restore", Long.toString(bytes), user, database,
                ownerRole == null ? "" : ownerRole, archived == null ? "" : archived);
        }

        /**
         * The databases a binary archive dump names, which a load into one database must map or refuse.
         *
         * @return their names in archive order; null for an engine whose dump names no database inside a binary
         *         archive (a text dump's own switch is {@link #databaseSwitchIn}, an RDB holds no names)
         * @throws MongoArchive.Unreadable when the file is no archive of this engine
         */
        public @Nullable Set<String> archivedDatabases(@NonNull DumpSource dump) throws IOException {
            return switch (this) {
                case MONGO -> MongoArchive.databasesIn(dump);
                case POSTGRES, MYSQL, REDIS -> null;
            };
        }

        /** Env for {@link #restoreFromStdinCommand}: the password, never in argv of the exec. */
        public List<String> restoreEnv(String password) {
            return dumpEnv(password);
        }

        /**
         * What {@link #restoreFromStdinCommand}'s stdin carries after the dump's last byte: what makes the load count,
         * so an input cut short before it loads nothing that lasts where the engine allows that.
         */
        public byte @NonNull [] restoreTrailer() {
            return switch (this) {
                case POSTGRES -> "\nCOMMIT;\n".getBytes(StandardCharsets.US_ASCII);
                case MYSQL, MONGO, REDIS -> new byte[0];
            };
        }

        /**
         * What a load that fails part way leaves of the database it loads into.
         *
         * AIDEV-NOTE: only PostgreSQL loads in one transaction. MySQL commits every DROP and CREATE TABLE on its own
         * and mongorestore --drop replaces collection by collection, so each table or collection the load reached is
         * dropped first and may stay empty or partly loaded. A redis restore swaps its whole RDB file, so it holds
         * either its previous data or the whole backup; its failure says which (RestoreFailure).
         */
        public @NonNull FailedLoad failedLoad() {
            return switch (this) {
                case POSTGRES -> FailedLoad.ROLLED_BACK;
                case MYSQL, MONGO -> FailedLoad.DROPPED_AS_LOADED;
                case REDIS -> FailedLoad.SWAPPED_WHOLE;
            };
        }

        /**
         * @return a scan of a dump as a restore's first pass streams it, for what this engine's load cannot hold
         *         ({@link PsqlInputScan}, which knows the extensions {@link #loadInput} blanks), null when nothing in its
         *         dump can break its load
         */
        public @Nullable PsqlInputScan loadScan() {
            return switch (this) {
                case POSTGRES -> new PsqlInputScan(POSTGRES_EXTENSIONS);
                case MYSQL, MONGO, REDIS -> null;
            };
        }

        /**
         * Whether a load into a SHARED engine's database logs in as that database's own user: PostgreSQL's database
         * is its user's, MySQL's user holds every privilege on it. A mongorestore stays root's, confined to the one
         * database by {@code --nsInclude}; Redis is never shared.
         */
        public boolean loadsAsOwner() {
            return switch (this) {
                case POSTGRES, MYSQL -> true;
                case MONGO, REDIS -> false;
            };
        }

        /**
         * Whether a load replaces the engine's data files and restarts the server around them, which an ephemeral
         * (tmpfs) data directory does not survive.
         */
        public boolean restoresByRestart() {
            return switch (this) {
                case REDIS -> true;
                case POSTGRES, MYSQL, MONGO -> false;
            };
        }

        /**
         * The first statement in a text dump's header that creates or connects to a database of its own (pg_dump
         * --create, pg_dumpall, mysqldump --databases), which a load into one named database cannot honour.
         *
         * AIDEV-NOTE: a HEADER scan: such a statement comes before the first table or data of the dump, so the scan
         * ends at the first table, COPY, INSERT or data section ({@link #headerVerdict}) or after
         * {@link ManagedDatabase#HEADER_SCAN_CHARS}, in fixed chunks keeping at most
         * {@link ManagedDatabase#HEADER_LINE_CHARS} of a line, so neither a large dump nor one without a newline is ever
         * held whole. It reads ISO-8859-1, which decodes every byte: the markers are ASCII and a dump need not be UTF-8.
         *
         * @return the offending statement, trimmed; null when none was found or the engine dumps no text
         */
        public @Nullable String databaseSwitchIn(@NonNull DumpSource dump) throws IOException {
            boolean text = switch (this) {
                case POSTGRES, MYSQL -> true;
                case REDIS, MONGO -> false;
            };
            if (!text) {
                return null;
            }
            long read = 0;
            char[] chunk = new char[64 * 1024];
            StringBuilder line = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(dump.open(), StandardCharsets.ISO_8859_1), 64 * 1024)) {
                int count;
                while (read < HEADER_SCAN_CHARS
                        && (count = reader.read(chunk, 0, (int) Math.min(chunk.length, HEADER_SCAN_CHARS - read)))
                            != -1) {
                    read += count;
                    for (int i = 0; i < count; i++) {
                        char c = chunk[i];
                        if (c != '\n') {
                            if (line.length() < HEADER_LINE_CHARS) {
                                line.append(c);
                            }
                            continue;
                        }
                        String verdict = headerVerdict(line.toString());
                        if (verdict != null) {
                            return HEADER_ENDED.equals(verdict) ? null : verdict;
                        }
                        line.setLength(0);
                    }
                }
            }
            // The last line, ended by the file or by the cap rather than a newline.
            String verdict = headerVerdict(line.toString());
            return verdict == null || HEADER_ENDED.equals(verdict) ? null : verdict;
        }

        /**
         * One header line read: the statement trimmed when it switches databases, {@link #HEADER_ENDED} when it
         * starts a table or data (so a data row is never read as a statement), null to read on.
         */
        private @Nullable String headerVerdict(@NonNull String line) {
            String statement = line.strip().toUpperCase(Locale.ROOT);
            boolean ends = switch (this) {
                case POSTGRES -> statement.startsWith("CREATE TABLE ") || statement.startsWith("CREATE UNLOGGED TABLE ")
                    || statement.startsWith("CREATE FOREIGN TABLE ") || statement.startsWith("INSERT ")
                    || (statement.startsWith("COPY ") && statement.contains(" FROM STDIN"))
                    || statement.startsWith("-- DATA FOR NAME:");
                case MYSQL -> statement.startsWith("CREATE TABLE ") || statement.startsWith("INSERT ")
                    || statement.startsWith("REPLACE ") || statement.startsWith("LOCK TABLES ")
                    || statement.startsWith("-- DUMPING DATA FOR TABLE ");
                case REDIS, MONGO -> true;
            };
            if (ends) {
                return HEADER_ENDED;
            }
            boolean switches = switch (this) {
                case POSTGRES -> statement.startsWith("CREATE DATABASE ") || statement.startsWith("\\CONNECT ")
                    || statement.startsWith("\\C ");
                case MYSQL -> statement.startsWith("CREATE DATABASE ") || MYSQL_USE.matcher(line).matches();
                case REDIS, MONGO -> false;
            };
            return switches ? line.strip() : null;
        }

        // AIDEV-NOTE: Probe over TCP (-h 127.0.0.1), not the unix socket. Postgres/MySQL run a
        // socket-only temporary server during init, so only the real server binds TCP. Mongo's
        // init server DOES bind TCP (127.0.0.1:27017, --auth removed) and the root user exists on it
        // before it shuts down, so an authenticated ping passes on it too: the probe also demands the
        // server enforce authorization (MONGO_READY_SCRIPT), which only the real server does. A probe
        // that answered the init server let a create return into its shutdown (BinaryBackupTest's
        // ECONNREFUSED on its first insert, 2026-11-29; read off mongo:7's docker-entrypoint.sh).
        public List<String> readyCommand(String user, String password, String database) {
            return switch (this) {
                case POSTGRES -> List.of("pg_isready", "-h", "127.0.0.1", "-p", String.valueOf(port),
                    "-U", user, "-d", database);
                case MYSQL -> List.of("sh", "-c", MYSQL_READY_SCRIPT, "hohenheim-ready", String.valueOf(port), user);
                case REDIS -> List.of("redis-cli", "-p", String.valueOf(port), "ping");
                // AIDEV-NOTE: mongosh where the image ships it (5.0+), the legacy `mongo`
                // shell where it does not -- mongo:4.4 is the LAST engine that runs without
                // AVX, and pinning it through the image column is exactly what a host like
                // starfleet (QEMU CPU, no AVX) needs. Both shells take the same flags. The
                // password rides the environment (readyEnv), never the argv, so neither
                // shell's command line carries it.
                case MONGO -> List.of("sh", "-c", MONGO_READY_SCRIPT,
                    "hohenheim-ready", String.valueOf(port), user);
            };
        }

        /** Env for {@link #readyCommand} (auth where the probe requires it). */
        public List<String> readyEnv(String password) {
            return switch (this) {
                case MYSQL -> List.of("MYSQL_PWD=" + password);
                case REDIS -> isUsablePassword(password) ? List.of("REDISCLI_AUTH=" + password) : List.of();
                case MONGO -> List.of(MONGO_PROBE_PASSWORD + "=" + password);
                default -> List.of();
            };
        }

        /**
         * The command asking the engine whether {@code user} logs in with the password in {@link #credentialCheckEnv},
         * dialled the way a consumer dials it: exit 0 is the engine admitting it, anything else is a refusal or a
         * check that could not ask, never told apart.
         *
         * AIDEV-NOTE: postgres dials the container's own network address, and refuses to run without one: the image
         * trusts the local socket and loopback TCP without a password, so a check there admits ANY password. Redis's
         * client exits zero on a NOAUTH reply, so its one success is the reply PONG, and a redis demanding no password
         * answers PONG to any: the check first pings WITHOUT a password and goes on only when that is refused with
         * NOAUTH. A shared mongo user lives in its own database, a dedicated one (the engine root) in admin.
         * DedicatedDatabasePasswordLiveTest proves each admits the current password and refuses the old one.
         *
         * @param shared whether {@code user} is a logical database's user on a shared engine
         * @throws IllegalArgumentException for mongo, when the user or a shared database fails
         *         {@link #isLogicalIdentifier}: both are spelled into its JavaScript
         */
        public List<String> credentialCheckCommand(String user, String database, boolean shared) {
            String port = String.valueOf(this.port);
            return switch (this) {
                case POSTGRES -> List.of("sh", "-c", POSTGRES_CHECK_SCRIPT, "hohenheim-check", port, user, database);
                case MYSQL -> List.of("sh", "-c", MYSQL_CHECK_SCRIPT, "hohenheim-check", port, user);
                case MONGO -> {
                    String authDatabase = shared ? database : "admin";
                    if (!isLogicalIdentifier(user) || !isLogicalIdentifier(authDatabase)) {
                        throw new IllegalArgumentException("Not a checkable mongo user or database: '" + user + "' in '"
                            + authDatabase + "' (allowed: [A-Za-z0-9._-], at most " + LOGICAL_IDENTIFIER_MAX + ")");
                    }
                    yield List.of("sh", "-c", MONGO_CHECK_SCRIPT, "hohenheim-check", port, user, authDatabase);
                }
                case REDIS -> List.of("sh", "-c", REDIS_CHECK_SCRIPT, "hohenheim-check", port);
            };
        }

        /** Env for {@link #credentialCheckCommand}: the password as each engine's client reads it, never in argv. */
        public List<String> credentialCheckEnv(String password) {
            return rootEnv(password);
        }

        /** The env variable the mongo probe reads its password from. */
        public static final String MONGO_PROBE_PASSWORD = "HOHENHEIM_MONGO_PROBE_PASSWORD";

        /** MySQL's superuser name: the one MYSQL_USER may not name. */
        static final String MYSQL_ROOT = "root";

        /**
         * The env variable every credential script reads the NEW password from: a logical user's on a shared engine,
         * a dedicated engine's own on a rotation ({@link #rotateOwnCommand}).
         */
        public static final String LOGICAL_PASSWORD = "HOHENHEIM_LOGICAL_PASSWORD";

        /** The longest logical database name, user or password the scripts accept. */
        public static final int LOGICAL_IDENTIFIER_MAX = 64;

        /**
         * The shortest NEW logical password: long enough that every log and console redacts it
         * ({@link KnownValueRedactor#MIN_LENGTH}) and never under twelve. A stored shorter one keeps working.
         */
        public static final int LOGICAL_PASSWORD_MIN = Math.max(12, KnownValueRedactor.MIN_LENGTH);

        /** The shell-picking prefix every mongo script shares (mongosh on 5.0+, legacy mongo below). */
        static final String MONGO_SHELL_PICK =
            "if command -v mongosh >/dev/null 2>&1; then shell=mongosh; else shell=mongo; fi;";

        /**
         * What a mongo root script prints last when every statement ran. The script spells it in two halves, so a
         * shell echoing the script's source (a syntax error's code frame) can never print it whole.
         */
        static final String MONGO_DONE = "hohenheim-ok";

        /** The prefix of each line a mongo root script answers with; the script prints only those lines on success. */
        static final String MONGO_ANSWER = "hohenheim-answer";

        /**
         * THE names of the programs a MySQL or MariaDB image has, the first line of every script that runs one:
         * {@code $client}, {@code $dump} and {@code $admin}.
         *
         * AIDEV-NOTE: measured 2026-12-30: mariadb:11 has only mariadb, mariadb-dump and mariadb-admin, mysql:8.0 and
         * 8.4 only mysql, mysqldump and mysqladmin, mariadb:10.11 both. No script may name one of them itself: a
         * MariaDB 11 server never became ready while the probe called mysqladmin. MariaDB's own names come first, as
         * its old ones are deprecated where an image still has them.
         */
        static final String MYSQL_PROGRAMS =
            "if command -v mariadb >/dev/null 2>&1; then client=mariadb; dump=mariadb-dump; admin=mariadb-admin;"
                + " else client=mysql; dump=mysqldump; admin=mysqladmin; fi\n";

        /** sh -c body; $1 port, $2 user; MYSQL_PWD via env. */
        static final String MYSQL_READY_SCRIPT = MYSQL_PROGRAMS
            + "exec \"$admin\" ping -h 127.0.0.1 -P \"$1\" -u \"$2\"";

        /** sh -c body; the dump program's own arguments; MYSQL_PWD via env. */
        static final String MYSQL_DUMP_SCRIPT = MYSQL_PROGRAMS + "exec \"$dump\" \"$@\"";

        /** sh -c body; $1 port, $2 user, $3 database; PGPASSWORD via env. */
        static final String POSTGRES_CHECK_SCRIPT = "a=$(hostname -i 2>/dev/null | cut -d ' ' -f 1)\n"
            + "case \"$a\" in ''|127.*|::1) echo 'hohenheim: the container has no network address to dial' >&2;"
            + " exit 1 ;; esac\n"
            + "exec psql -w -h \"$a\" -p \"$1\" -U \"$2\" -d \"$3\" -tA -c 'SELECT 1'";

        /** sh -c body; $1 port, $2 user; MYSQL_PWD via env. */
        static final String MYSQL_CHECK_SCRIPT = MYSQL_PROGRAMS
            + "exec \"$client\" -h 127.0.0.1 -P \"$1\" -u \"$2\" -N -e 'SELECT 1'";

        /** sh -c body; $1 port, $2 user, $3 the database it authenticates in; the password in MONGO_PROBE_PASSWORD. */
        static final String MONGO_CHECK_SCRIPT = mongoScript("$3",
            mongoAnswer("db.getSiblingDB('$3').runCommand({ ping: 1 }).ok"));

        /**
         * sh -c body; $1 port; REDISCLI_AUTH via env. Prints the reply either way. The unauthenticated ping runs in the
         * command substitution's own subshell, the password unset there only.
         */
        static final String REDIS_CHECK_SCRIPT = "out=$(unset REDISCLI_AUTH; redis-cli -p \"$1\" ping 2>&1)\n"
            + "case \"$out\" in *NOAUTH*) ;; *) printf 'hohenheim: redis answered a ping without a password with %s,"
            + " not NOAUTH: it demands no password\\n' \"$out\"; exit 1 ;; esac\n"
            + "out=$(redis-cli -p \"$1\" ping 2>&1) || { printf '%s\\n' \"$out\";"
            + " exit 1; }\n"
            + "printf '%s\\n' \"$out\"\n"
            + "[ \"$out\" = PONG ]";

        /**
         * An {@code sh -c} body running ONE line of JavaScript as the engine root: $1 the port, $2 the root user, the
         * root password in {@link #MONGO_PROBE_PASSWORD}. On success it prints what the line printed through
         * {@code print('hohenheim' + '-answer ' + value)}, one value per line, and nothing else.
         *
         * AIDEV-NOTE: NO password rides the shell's argv. The JavaScript reaches the shell on STDIN, from a
         * here-document the outer shell expands, and the root authenticates INSIDE it ({@code db.auth}) instead of
         * through {@code --password}, which put the expanded root password in the engine container's process table
         * for as long as the shell ran. The root password is never spelled into the JavaScript either: mongosh reads it
         * from its own environment ({@code process.env}) and nothing touches the disk; only the legacy {@code mongo}
         * shell (4.4, no process object) reads it with {@code cat()} from a 0600 file in a private directory
         * ({@link #PRIVATE_DIRECTORY}) the script removes on exit or on a signal. Proven against mongo:7 and mongo:4.4
         * with a password holding quotes and a dollar sign.
         *
         * AIDEV-NOTE: the line is ONE line on purpose: mongosh evaluates stdin line by line and goes on after a
         * failed line, so an authentication failure must abort the very line that holds the work. A script read
         * from stdin does not reliably fail its exit code, so success is the exit code AND {@link #MONGO_DONE}.
         */
        static String mongoRootScript(String javascript) {
            return mongoScript("admin", javascript);
        }

        /**
         * {@link #mongoRootScript} authenticating $2 in {@code authDatabase}, spelled into the JavaScript (a literal or
         * a positional parameter the outer shell expands), instead of in admin.
         */
        static String mongoScript(String authDatabase, String javascript) {
            return MONGO_SHELL_PICK
                + " if [ \"$shell\" = mongo ]; then " + PRIVATE_DIRECTORY
                + " (umask 077; printf '%s' \"$" + MONGO_PROBE_PASSWORD + "\" > \"$d/root\") || exit 1; fi\n"
                + "out=$(\"$shell\" --host 127.0.0.1 --port \"$1\" --quiet 2>&1 <<HOHENHEIM_JS\n"
                + "var hohenheimRoot = typeof process === 'object' ? process.env." + MONGO_PROBE_PASSWORD
                + " : cat('$d/root'); if (!db.getSiblingDB('" + authDatabase + "').auth('$2', hohenheimRoot)) {"
                + " throw new Error('hohenheim: the user could not authenticate'); } "
                + javascript + " print('hohenheim' + '-ok');\n"
                + "HOHENHEIM_JS\n"
                + ") || { printf '%s\\n' \"$out\"; exit 1; }\n"
                + "case \"$out\" in *" + MONGO_DONE + "*) ;; *) printf '%s\\n' \"$out\"; exit 1 ;; esac\n"
                + "printf '%s\\n' \"$out\" | sed -n 's/^.*" + MONGO_ANSWER + " //p'";
        }

        /** The JavaScript expression a mongo root script prints {@code value} with. */
        static String mongoAnswer(String value) {
            return "print('hohenheim' + '-answer ' + " + value + ");";
        }

        // -- logical databases on a shared engine -----------------------------------

        /**
         * Whether a value may be a logical database's name, user or password.
         *
         * AIDEV-NOTE: the scripts below interpolate these three values into a shell
         * body and from there into SQL / JavaScript, and the legacy {@code mongo} shell
         * has no way to read an environment variable, so the values cannot ride the env
         * lane the way a probe password does. Rather than escape for three grammars
         * that each quote differently, a shared placement REFUSES anything outside
         * {@code [A-Za-z0-9._-]}. The generated password ({@code Secrets.generatePassword},
         * url-safe base64) always passes; an operator-typed one that does not is refused
         * by name at create, never mangled.
         */
        public static boolean isLogicalIdentifier(@Nullable String value) {
            if (value == null || value.isEmpty() || value.length() > LOGICAL_IDENTIFIER_MAX) {
                return false;
            }
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
                if (!ok) {
                    return false;
                }
            }
            return true;
        }

        /** Whether a NEW logical password may be set: a {@link #isLogicalIdentifier} of at least {@link #LOGICAL_PASSWORD_MIN}. */
        public static boolean isNewLogicalPassword(@Nullable String value) {
            return value != null && isLogicalIdentifier(value) && value.length() >= LOGICAL_PASSWORD_MIN;
        }

        /**
         * The command that creates (or, when it already exists, re-credentials) ONE
         * logical database plus a user owning exactly it, run as the engine's root inside
         * the engine container, then makes the database's extensions where they lack. Idempotent: a second run with
         * the same values changes nothing.
         *
         * @param extensions the record's own ({@link #extensionsOf}); an engine making none ignores them
         * @throws UnsupportedOperationException for an engine without logical databases
         * @throws IllegalArgumentException when a value fails {@link #isLogicalIdentifier}
         */
        public List<String> createLogicalCommand(String rootUser, String database, String user,
                                                 @NonNull List<String> extensions) {
            requireLogical(rootUser, database, user);
            return switch (this) {
                case MONGO -> List.of("sh", "-c", MONGO_CREATE_SCRIPT, "hohenheim-create",
                    String.valueOf(port), rootUser, database, user);
                case MYSQL -> List.of("sh", "-c", MYSQL_CREATE_SCRIPT, "hohenheim-create",
                    rootUser, database, user, mysqlGrantPattern(database));
                case POSTGRES -> {
                    List<String> command = new ArrayList<>(List.of("sh", "-c", POSTGRES_CREATE_SCRIPT,
                        "hohenheim-create", rootUser, database, user));
                    command.addAll(extensions);
                    yield List.copyOf(command);
                }
                case REDIS -> throw noLogical();
            };
        }

        /**
         * The command that removes a logical database's user and, when asked, its data.
         *
         * AIDEV-NOTE: {@code dropData == false} means "revoke access, keep the bytes":
         * the user is dropped (Postgres: the role loses LOGIN, because a role owning a
         * database cannot be dropped while the database stands). The data then sits on
         * the engine under a name no record describes, which the reconciler cannot see;
         * the operator who asked for it owns that.
         */
        public List<String> dropLogicalCommand(String rootUser, String database, String user,
                                               boolean dropData) {
            requireLogical(rootUser, database, user);
            String data = dropData ? "1" : "0";
            return switch (this) {
                case MONGO -> List.of("sh", "-c", MONGO_DROP_SCRIPT, "hohenheim-drop",
                    String.valueOf(port), rootUser, database, user, data);
                case MYSQL -> List.of("sh", "-c", MYSQL_DROP_SCRIPT, "hohenheim-drop",
                    rootUser, database, user, data);
                case POSTGRES -> List.of("sh", "-c", POSTGRES_DROP_SCRIPT, "hohenheim-drop",
                    rootUser, database, user, data);
                case REDIS -> throw noLogical();
            };
        }

        /**
         * The command printing a CONTENT fingerprint of one database: equal output on two engines of the same kind
         * means the landed database holds exactly what the dump carried. Mongo's {@code dbHash} (per-collection md5 plus
         * the database md5), MySQL a sha256 of its rows as mysqldump prints them, Postgres a per-table row count plus an
         * md5 over the ordered row texts, Redis a sha1 of every key with its type, expiry and value, per logical
         * database, beside its key count.
         *
         * AIDEV-NOTE: every script fails when any of its stages fails and never prints nothing: a header line leads
         * the answer, so an empty database still prints one, and a stage that failed (a pipe's first client, a
         * dbHash that answered ok:0, a redis-cli that took an error reply) exits non-zero. A failing first stage
         * used to print nothing, and two nothings compared equal.
         *
         * AIDEV-NOTE: MySQL is compared by what its dump SAYS, never by its stored bits. mysqldump prints a FLOAT in
         * six significant digits, so a loaded FLOAT differs from the one dumped in its last bits, and CHECKSUM TABLE
         * refused a WordPress move whose data was right (live, 2026-12-04: wp_blc_links' request_duration float).
         * mysqldump has no option that prints floats exactly, and the reference manual says so for every dump
         * ("Problems with Floating-Point Values", MySQL 8.0 B.3.4.8: tables with floating-point columns dumped and
         * reloaded "might differ"). A landed database dumps to the same rows text as the database it came from (a
         * printed float reads back as the float that prints the same), so equal digests mean the landing holds what
         * the dump carried and a changed row still differs; CarriedDatabasesLiveTest proves both on real engines.
         *
         * AIDEV-NOTE: Postgres reads its rows as text in session settings pinned by the script (PGOPTIONS), the way
         * pg_dump pins its own: float digits, time zone, date, interval, bytea and money spellings. Unpinned, two
         * servers of other settings printed equal rows in other words, and a server set to fewer float digits read
         * rows rounded below what pg_dump carries.
         *
         * AIDEV-NOTE: Redis's digest is read through EVAL, a sha1 over each key's name, type, whether it expires and
         * value as the read commands answer them (a set's and a hash's members sorted). Its own DEBUG DIGEST is no way:
         * Redis 7 blocks DEBUG unless the server was started with {@code enable-debug-command} (default {@code no},
         * immutable at runtime; redis.conf of 7.0), and an engine started before could not move until restarted. DUMP
         * is no way either: its payload carries the in-memory encoding, which a load of the same RDB may choose
         * otherwise. A key type the script does not read fails the fingerprint rather than leaving it out. The script
         * reads every key of a database in one EVAL, which holds the engine for as long; the app is stopped by then.
         * It runs with {@link #fingerprintEnv}, Redis having no logical databases and so no {@link #logicalEnv}.
         */
        public List<String> fingerprintCommand(String rootUser, String database) {
            return switch (this) {
                case MONGO -> {
                    requireLogical(rootUser, database, rootUser);
                    yield List.of("sh", "-c", MONGO_FINGERPRINT_SCRIPT, "hohenheim-fingerprint",
                        String.valueOf(port), rootUser, database);
                }
                case MYSQL -> {
                    requireLogical(rootUser, database, rootUser);
                    List<String> command = new ArrayList<>(List.of("sh", "-c", MYSQL_FINGERPRINT_SCRIPT,
                        "hohenheim-fingerprint", rootUser, database));
                    command.addAll(MYSQL_DUMP_OPTIONS);
                    command.addAll(MYSQL_FINGERPRINT_OPTIONS);
                    yield List.copyOf(command);
                }
                case POSTGRES -> {
                    requireLogical(rootUser, database, rootUser);
                    yield List.of("sh", "-c", POSTGRES_FINGERPRINT_SCRIPT,
                        "hohenheim-fingerprint", rootUser, database);
                }
                case REDIS -> List.of("sh", "-c", REDIS_FINGERPRINT_SCRIPT, "hohenheim-fingerprint",
                    String.valueOf(port));
            };
        }

        /** The environment {@link #fingerprintCommand} runs with: the engine root's password as its client reads it. */
        public List<String> fingerprintEnv(String rootPassword) {
            return rootEnv(rootPassword);
        }

        /**
         * The command printing how many bytes one database holds, as the engine itself counts them: Postgres's
         * {@code pg_database_size}, MySQL's data and index length of its tables, Mongo's data and index size
         * ({@code dbStats}), Redis's used memory; a move between servers judges its room by it before anything stops.
         *
         * AIDEV-NOTE: an estimate of the dump, never its size: a dump of compressed or fragmented data differs. Each
         * script prints the one number or fails; runs with {@link #fingerprintEnv}.
         */
        public List<String> sizeCommand(String rootUser, String database) {
            return switch (this) {
                case MONGO -> {
                    requireLogical(rootUser, database, rootUser);
                    yield List.of("sh", "-c", MONGO_SIZE_SCRIPT, "hohenheim-size", String.valueOf(port), rootUser,
                        database);
                }
                case MYSQL -> {
                    requireLogical(rootUser, database, rootUser);
                    yield List.of("sh", "-c", MYSQL_SIZE_SCRIPT, "hohenheim-size", rootUser, database);
                }
                case POSTGRES -> {
                    requireLogical(rootUser, database, rootUser);
                    yield List.of("sh", "-c", POSTGRES_SIZE_SCRIPT, "hohenheim-size", rootUser, database);
                }
                case REDIS -> List.of("sh", "-c", REDIS_SIZE_SCRIPT, "hohenheim-size", String.valueOf(port));
            };
        }

        /**
         * The command printing how many connections the RUNNING server takes and how many of them it keeps for
         * administrators ({@code 100 3}), then per user the connections it holds now ({@code shop 12}), its own left
         * out. Runs with {@link #fingerprintEnv}, as root: an administrator still gets in when the apps hold the rest.
         */
        public @NonNull List<String> connectionsCommand(@NonNull String rootUser) {
            return switch (this) {
                case POSTGRES -> List.of("sh", "-c", POSTGRES_CONNECTIONS_SCRIPT, "hohenheim-connections", rootUser);
                case MYSQL -> List.of("sh", "-c", MYSQL_CONNECTIONS_SCRIPT, "hohenheim-connections", rootUser);
                case MONGO, REDIS -> throw new UnsupportedOperationException(this + " is not asked its connections");
            };
        }

        /**
         * Whether a program's own words say this engine refused it a connection because none was free.
         *
         * AIDEV-NOTE: the servers' own words, measured 2026-12-30: PostgreSQL's SQLSTATE 53300 also stands for a
         * limit of one role or database ("too many connections for role"), which more connections would not help, so
         * the code alone is no sign.
         */
        boolean saysNoneFree(@NonNull String printed) {
            String said = BlastString.lower(printed);
            return switch (this) {
                case POSTGRES -> said.contains("sorry, too many clients already")
                    || said.contains("remaining connection slots are reserved");
                case MYSQL -> MYSQL_NONE_FREE.matcher(said).find();
                case MONGO, REDIS -> false;
            };
        }

        /**
         * The command printing how many objects of its own one logical database holds, or {@code absent} when it does
         * not exist: relations, routines, types, schemas, large objects, extensions, event triggers, foreign servers
         * and publications (Postgres, never what an extension Hohenheim provides holds: {@link #POSTGRES_OWN_OBJECT}),
         * tables, views, routines, events and triggers (MySQL), collections (Mongo, where a database without one does
         * not exist).
         */
        public List<String> logicalObjectsCommand(String rootUser, String database) {
            requireLogical(rootUser, database, rootUser);
            return switch (this) {
                case MONGO -> List.of("sh", "-c", MONGO_OBJECTS_SCRIPT, "hohenheim-objects",
                    String.valueOf(port), rootUser, database);
                case MYSQL -> List.of("sh", "-c", MYSQL_OBJECTS_SCRIPT, "hohenheim-objects", rootUser, database);
                case POSTGRES -> List.of("sh", "-c", POSTGRES_OBJECTS_SCRIPT, "hohenheim-objects", rootUser,
                    database);
                case REDIS -> throw noLogical();
            };
        }

        /**
         * The command printing whether a logical database of the name and a user of the name exist on the engine, as
         * two counts ({@code 0 0}: neither): what a move asks before it makes either, since it never touches a name it
         * did not make.
         */
        public List<String> logicalPresenceCommand(String rootUser, String database, String user) {
            requireLogical(rootUser, database, user);
            return switch (this) {
                case MONGO -> List.of("sh", "-c", MONGO_PRESENCE_SCRIPT, "hohenheim-presence",
                    String.valueOf(port), rootUser, database, user);
                case MYSQL -> List.of("sh", "-c", MYSQL_PRESENCE_SCRIPT, "hohenheim-presence", rootUser, database,
                    user);
                case POSTGRES -> List.of("sh", "-c", POSTGRES_PRESENCE_SCRIPT, "hohenheim-presence", rootUser,
                    database, user);
                case REDIS -> throw noLogical();
            };
        }

        /**
         * The command that re-asserts a logical database's TENANT ISOLATION on a shared
         * engine, as root. Idempotent; safe on every run.
         *
         * Postgres revokes PUBLIC's connect engine-wide ({@link #POSTGRES_ISOLATE_SCRIPT}),
         * which covers this database too; MySQL re-grants the user on the escaped database
         * pattern and revokes a wildcard grant left from before ({@link #MYSQL_GRANT_SCRIPT}).
         *
         * @return null for an engine whose logical databases need no repair: a Mongo user
         *         lives in its own database with dbOwner on exactly it and nothing else
         * @throws UnsupportedOperationException for an engine without logical databases
         */
        public @Nullable List<String> isolationCommand(String rootUser, String database, String user) {
            requireLogical(rootUser, database, user);
            return switch (this) {
                case POSTGRES -> List.of("sh", "-c", POSTGRES_ISOLATE_SCRIPT, "hohenheim-isolate",
                    rootUser);
                case MYSQL -> List.of("sh", "-c", MYSQL_GRANT_SCRIPT, "hohenheim-isolate",
                    rootUser, database, user, mysqlGrantPattern(database));
                case MONGO -> null;
                case REDIS -> throw noLogical();
            };
        }

        /**
         * The command printing how many objects of the database are NOT owned by (Postgres)
         * or not defined by (MySQL) {@code user}: "0" is the only clean answer. The content
         * fingerprint cannot see this, because two databases holding equal rows under
         * different owners fingerprint the same.
         *
         * @return null for an engine with no per-object owner (Mongo)
         * @throws UnsupportedOperationException for an engine without logical databases
         */
        public @Nullable List<String> foreignOwnershipCommand(String rootUser, String database,
                                                              String user) {
            requireLogical(rootUser, database, user);
            return switch (this) {
                case POSTGRES -> List.of("sh", "-c", POSTGRES_FOREIGN_OWNER_SCRIPT,
                    "hohenheim-ownership", rootUser, database, user);
                case MYSQL -> List.of("sh", "-c", MYSQL_FOREIGN_DEFINER_SCRIPT,
                    "hohenheim-ownership", rootUser, database, user);
                case MONGO -> null;
                case REDIS -> throw noLogical();
            };
        }

        /**
         * A database name as a MySQL GRANT pattern: {@code _} escaped, since GRANT reads it
         * as a single-character wildcard ({@code %} is outside the logical-identifier set).
         */
        static String mysqlGrantPattern(String database) {
            return database.replace("_", "\\_");
        }

        /**
         * Env for the three logical commands: the root password the way the probe and the
         * dump carry it, plus the new user's password under {@link #LOGICAL_PASSWORD}.
         */
        public List<String> logicalEnv(String rootPassword, @Nullable String userPassword) {
            if (!supportsLogicalDatabases()) {
                throw noLogical();
            }
            List<String> env = new ArrayList<>(rootEnv(rootPassword));
            if (userPassword != null) {
                env.add(LOGICAL_PASSWORD + "=" + userPassword);
            }
            return env;
        }

        /** The engine root's password as each engine's client reads it from its environment. */
        private List<String> rootEnv(String rootPassword) {
            return switch (this) {
                case MONGO, REDIS -> readyEnv(rootPassword);
                case MYSQL, POSTGRES -> dumpEnv(rootPassword);
            };
        }

        /**
         * The command that sets a DEDICATED engine's own credential to the password in {@link #LOGICAL_PASSWORD},
         * run inside it as its root with the current password ({@link #rotateEnv}); idempotent.
         *
         * AIDEV-NOTE: a dedicated engine was initialised ONCE from its environment ({@link #env}, {@link #secretEnv}),
         * so its password lives in the data directory, and each engine holds it in its own place: postgres's
         * superuser IS the record's user; mysql gave root (localhost and %) and the record's user (MYSQL_USER) the one
         * password, all three change together; mongo's record user is the root in {@code admin}; redis has only
         * {@code requirepass}, which CONFIG SET changes in the running process and the next container start takes
         * from the container's environment ({@link #containerCommand}), a create from the instance's stored one. The new
         * password reaches every client on stdin, the current one through the environment, never an argument.
         *
         * @param rootUser the record's user, the engine's root (postgres, mongo) or MYSQL_USER (mysql, unless root)
         * @throws IllegalArgumentException when the user fails {@link #isLogicalIdentifier}: it is spelled into
         *         SQL and JavaScript (redis has no user)
         */
        public List<String> rotateOwnCommand(String rootUser) {
            if (credentialNamesUser() && !isLogicalIdentifier(rootUser)) {
                throw new IllegalArgumentException("Not a rotatable user for " + this + ": '" + rootUser
                    + "' (allowed: [A-Za-z0-9._-], at most " + LOGICAL_IDENTIFIER_MAX + ")");
            }
            return switch (this) {
                case POSTGRES -> List.of("sh", "-c", POSTGRES_ROTATE_SCRIPT, "hohenheim-rotate", rootUser);
                case MYSQL -> List.of("sh", "-c", MYSQL_ROTATE_SCRIPT, "hohenheim-rotate", rootUser);
                case MONGO -> List.of("sh", "-c", MONGO_ROTATE_SCRIPT, "hohenheim-rotate", String.valueOf(port),
                    rootUser);
                case REDIS -> List.of("sh", "-c", REDIS_ROTATE_SCRIPT, "hohenheim-rotate", String.valueOf(port));
            };
        }

        /** Env for {@link #rotateOwnCommand}: the current root password and the new one, never in argv. */
        public List<String> rotateEnv(String currentPassword, String newPassword) {
            List<String> env = new ArrayList<>(rootEnv(currentPassword));
            env.add(LOGICAL_PASSWORD + "=" + newPassword);
            return env;
        }

        private void requireLogical(String... values) {
            if (!supportsLogicalDatabases()) {
                throw noLogical();
            }
            for (String value : values) {
                if (!isLogicalIdentifier(value)) {
                    throw new IllegalArgumentException("Not a logical-database identifier for "
                        + this + ": '" + value + "' (allowed: [A-Za-z0-9._-], at most " + LOGICAL_IDENTIFIER_MAX + ")");
                }
            }
        }

        private UnsupportedOperationException noLogical() {
            return new UnsupportedOperationException(this + " has no logical databases;"
                + " a " + token + " managed database is always dedicated");
        }

        /**
         * sh -c body; $1 port, $2 root user, $3 database, $4 user; passwords via env. The new user's password is
         * spelled into the JavaScript the script reads on stdin ({@link #mongoRootScript}), which the logical
         * identifier rule makes safe; never an argument.
         */
        static final String MONGO_CREATE_SCRIPT = mongoRootScript(
            "var target = db.getSiblingDB('$3'); var roles = [{role: 'dbOwner', db: '$3'}];"
            + " if (target.getUser('$4')) { target.updateUser('$4', {pwd: '$" + LOGICAL_PASSWORD + "', roles: roles}); }"
            + " else { target.createUser({user: '$4', pwd: '$" + LOGICAL_PASSWORD + "', roles: roles}); }");

        /** sh -c body; $1 port, $2 root user, $3 database, $4 user, $5 drop data (1/0). */
        static final String MONGO_DROP_SCRIPT = mongoRootScript(
            "var target = db.getSiblingDB('$3'); if (target.getUser('$4')) { target.dropUser('$4'); }"
            + " if ('$5' === '1') { target.dropDatabase(); }");

        /** sh -c body; $1 port, $2 root user, $3 database. */
        static final String MONGO_FINGERPRINT_SCRIPT = mongoRootScript(
            "var r = db.getSiblingDB('$3').runCommand({dbHash: 1});"
            + " if (!r || r.ok != 1 || typeof r.md5 !== 'string') {"
            + " throw new Error('hohenheim: dbHash failed: ' + (r && (r.errmsg || r.code))); }"
            + " var names = Object.keys(r.collections || {}).sort(); var out = [];"
            + " for (var i = 0; i < names.length; i++) { out.push(names[i] + '=' + r.collections[names[i]]); }"
            + " " + mongoAnswer("'collections=' + names.length + ' ' + out.join(' ') + ' md5=' + r.md5"));

        /** sh -c body; $1 port, $2 root user, $3 database. Prints how many collections the database holds. */
        static final String MONGO_OBJECTS_SCRIPT = mongoRootScript(
            "var names = db.getSiblingDB('$3').getCollectionNames(); "
                + mongoAnswer("(names.length ? names.length : 'absent')"));

        /**
         * sh -c body; $1 port, $2 root user, $3 database, $4 user. Prints whether the database is listed and whether
         * it holds the user, as two counts.
         */
        static final String MONGO_PRESENCE_SCRIPT = mongoRootScript(
            "var listed = db.adminCommand({listDatabases: 1, nameOnly: true});"
                + " if (!listed || listed.ok != 1) { throw new Error('hohenheim: listDatabases failed'); }"
                + " var found = 0; for (var i = 0; i < listed.databases.length; i++) {"
                + " if (listed.databases[i].name === '$3') { found = 1; } }"
                + " var user = db.getSiblingDB('$3').getUser('$4') ? 1 : 0; "
                + mongoAnswer("found + ' ' + user"));

        /** sh -c body; $1 port, $2 root user (the record's own on a dedicated engine); the new password via env. */
        static final String MONGO_ROTATE_SCRIPT = mongoRootScript(
            "db.getSiblingDB('admin').changeUserPassword('$2', '$" + LOGICAL_PASSWORD + "');");

        /** sh -c body; $1 the superuser, the record's own; PGPASSWORD + LOGICAL_PASSWORD via env, the SQL on stdin. */
        static final String POSTGRES_ROTATE_SCRIPT = "set -e\n"
            + "psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres <<HOHENHEIM_SQL\n"
            + "ALTER ROLE \"$1\" WITH PASSWORD '$" + LOGICAL_PASSWORD + "';\n"
            + "HOHENHEIM_SQL";

        /**
         * sh -c body; $1 the record's user (MYSQL_USER, or root itself); MYSQL_PWD (root's current password) +
         * LOGICAL_PASSWORD via env, the statements on stdin. The image creates root at localhost and, unless
         * MYSQL_ROOT_HOST says otherwise, at %; IF EXISTS leaves out the one it did not create.
         */
        static final String MYSQL_ROTATE_SCRIPT = "set -e\n"
            + MYSQL_PROGRAMS
            + "if [ \"$1\" = " + MYSQL_ROOT + " ]; then own=; else own=\"ALTER USER '$1'@'%' IDENTIFIED BY '$"
            + LOGICAL_PASSWORD + "';\"; fi\n"
            + "\"$client\" -u " + MYSQL_ROOT + " <<HOHENHEIM_SQL\n"
            + "$own ALTER USER IF EXISTS '" + MYSQL_ROOT + "'@'localhost' IDENTIFIED BY '$" + LOGICAL_PASSWORD + "';"
            + " ALTER USER IF EXISTS '" + MYSQL_ROOT + "'@'%' IDENTIFIED BY '$" + LOGICAL_PASSWORD + "';\n"
            + "HOHENHEIM_SQL";

        /**
         * sh -c body; $1 port; REDISCLI_AUTH (the current password) + LOGICAL_PASSWORD via env, the command on stdin.
         * redis-cli exits zero on an error reply, so the one success is the reply {@code OK}.
         */
        static final String REDIS_ROTATE_SCRIPT = "out=$(redis-cli -p \"$1\" 2>&1 <<HOHENHEIM_REDIS\n"
            + "CONFIG SET requirepass $" + LOGICAL_PASSWORD + "\n"
            + "HOHENHEIM_REDIS\n"
            + ") || { printf '%s\\n' \"$out\"; exit 1; }\n"
            + "printf '%s\\n' \"$out\"\n"
            + "[ \"$out\" = OK ]";

        /**
         * sh -c body; $1 root user, $2 database, $3 user, $4 the GRANT pattern of the
         * database ({@link #mysqlGrantPattern}); passwords via env. Exits 0 without
         * granting when the user does not exist.
         *
         * AIDEV-NOTE: {@code _} is a WILDCARD in a MySQL GRANT's database name, so
         * {@code GRANT ... ON `shop_db`.*} also reached a database named {@code shopXdb}
         * on the same shared engine. The grant names the escaped pattern, and a grant
         * that still stands on the unescaped spelling (every database created before
         * 2026-09-23) is revoked AFTER it, so the tenant never loses its own database in
         * between: this script IS the repair {@code DatabaseEngines.reconcileIsolation}
         * runs against existing grants.
         */
        static final String MYSQL_GRANT_SCRIPT = MYSQL_PROGRAMS
            + "if [ \"$(\"$client\" -u \"$1\" -N -B -e \"SELECT COUNT(*) FROM"
            + " mysql.user WHERE User = '$3'"
            + " AND Host = '%'\")\" = 0 ]; then exit 0; fi; \"$client\" -u \"$1\" -e \"GRANT ALL PRIVILEGES"
            + " ON \\`$4\\`.* TO '$3'@'%'\" || exit 1; if [ \"$2\" != \"$4\" ] && [ \"$(\"$client\" -u \"$1\""
            + " -N -B -e \"SELECT COUNT(*) FROM mysql.db WHERE User = '$3' AND Host = '%' AND Db ="
            + " '$2'\")\" != 0 ]; then exec \"$client\" -u \"$1\" -e \"REVOKE ALL PRIVILEGES ON \\`$2\\`.*"
            + " FROM '$3'@'%'\"; fi";

        /**
         * sh -c body; $1 root user, $2 database, $3 user, $4 grant pattern; MYSQL_PWD + LOGICAL_PASSWORD via env. The
         * password statements reach the client on stdin, never through {@code -e} (see {@link #MONGO_CREATE_SCRIPT}).
         */
        static final String MYSQL_CREATE_SCRIPT = "set -e\n" + MYSQL_PROGRAMS
            + "\"$client\" -u \"$1\" <<HOHENHEIM_SQL\n"
            + "CREATE DATABASE IF NOT EXISTS \\`$2\\`;"
            + " CREATE USER IF NOT EXISTS '$3'@'%' IDENTIFIED BY '$" + LOGICAL_PASSWORD + "';"
            + " ALTER USER '$3'@'%' IDENTIFIED BY '$" + LOGICAL_PASSWORD + "';\n"
            + "HOHENHEIM_SQL\n"
            + MYSQL_GRANT_SCRIPT;

        /** sh -c body; $1 root user, $2 database, $3 user, $4 drop data (1/0). */
        static final String MYSQL_DROP_SCRIPT = MYSQL_PROGRAMS + "\"$client\" -u \"$1\" -e"
            + " \"DROP USER IF EXISTS '$3'@'%'; FLUSH PRIVILEGES;\" &&"
            + " if [ \"$4\" = 1 ]; then exec \"$client\" -u \"$1\" -e"
            + " \"DROP DATABASE IF EXISTS \\`$2\\`;\"; fi";

        /**
         * sh -c body; $1 root user, $2 database, then mysqldump's options. A header line, then one line with the sha256
         * of the database's rows as mysqldump prints them; a database that does not exist, a dump that fails or no
         * digest fails.
         *
         * AIDEV-NOTE: the table names are TENANT-CONTROLLED and this runs as root: they never pass through the shell
         * or into SQL text, mysqldump reads them itself. The dump's failure is told through a file in the private
         * directory, because a pipe's exit status is its last stage's and sh has no pipefail everywhere.
         */
        static final String MYSQL_FINGERPRINT_SCRIPT = MYSQL_PROGRAMS
            + "set -e; u=\"$1\"; db=\"$2\"; shift 2; " + PRIVATE_DIRECTORY
            + " [ \"$(\"$client\" -u \"$u\" -N -B -e \"SELECT COUNT(*) FROM"
            + " information_schema.schemata WHERE schema_name = '$db'\")\" = 1 ] || { echo \"hohenheim: no database"
            + " $db\" >&2; exit 1; };"
            + " sum=$( { \"$dump\" \"$@\" -u \"$u\" \"$db\" || echo failed > \"$d/dump\"; } | sha256sum );"
            + " [ ! -e \"$d/dump\" ] || { echo \"hohenheim: the dump of $db failed\" >&2; exit 1; };"
            + " sum=${sum%% *}; case \"$sum\" in ''|*[!0-9a-f]*) echo \"hohenheim: no digest of $db\" >&2; exit 1 ;;"
            + " esac; echo hohenheim-fingerprint; echo \"rows sha256=$sum\"";

        /**
         * sh -c body; $1 root user, $2 database. Prints how many tables and views, routines, events and triggers it
         * holds, or {@code absent}.
         */
        static final String MYSQL_OBJECTS_SCRIPT = MYSQL_PROGRAMS
            + "exec \"$client\" -u \"$1\" -N -B -e \"SELECT IF((SELECT COUNT(*) FROM"
            + " information_schema.schemata WHERE schema_name = '$2') = 0, 'absent', (SELECT COUNT(*)"
            + " FROM information_schema.tables WHERE table_schema = '$2') + (SELECT COUNT(*) FROM"
            + " information_schema.routines WHERE routine_schema = '$2') + (SELECT COUNT(*) FROM"
            + " information_schema.events WHERE event_schema = '$2') + (SELECT COUNT(*) FROM"
            + " information_schema.triggers WHERE trigger_schema = '$2'))\"";

        /** sh -c body; $1 root user, $2 database, $3 user. Prints how many databases and users carry the names. */
        static final String MYSQL_PRESENCE_SCRIPT = MYSQL_PROGRAMS
            + "exec \"$client\" -u \"$1\" -N -B -e \"SELECT CONCAT((SELECT COUNT(*)"
            + " FROM information_schema.schemata WHERE schema_name = '$2'), ' ', (SELECT COUNT(*) FROM mysql.user"
            + " WHERE User = '$3'))\"";

        /**
         * sh -c body; $1 root user, $2 database, $3 user. Prints how many views, routines,
         * triggers and events of the database carry a DEFINER other than the user.
         */
        static final String MYSQL_FOREIGN_DEFINER_SCRIPT = MYSQL_PROGRAMS
            + "exec \"$client\" -u \"$1\" -N -B -e \"SELECT (SELECT COUNT(*)"
            + " FROM information_schema.views"
            + " WHERE table_schema = '$2' AND definer <> '$3@%') + (SELECT COUNT(*) FROM"
            + " information_schema.routines WHERE routine_schema = '$2' AND definer <> '$3@%') +"
            + " (SELECT COUNT(*) FROM information_schema.triggers WHERE trigger_schema = '$2' AND"
            + " definer <> '$3@%') + (SELECT COUNT(*) FROM information_schema.events WHERE event_schema"
            + " = '$2' AND definer <> '$3@%')\"";

        /**
         * THE extensions every new PostgreSQL database gets where its image offers them, in the order they are made.
         *
         * AIDEV-NOTE: pg_trgm since 2026-12-07 (QuirkyQuarters' first migration creates it). Measured that day: both
         * pgvector/pgvector:pg19 and postgres:17-alpine offer pg_trgm 1.6 and their pg_trgm.control says trusted =
         * true; only the pgvector image offers vector, whose control file names no trust.
         */
        static final List<ProvidedExtension> POSTGRES_EXTENSIONS = List.of(new ProvidedExtension("vector", false),
            new ProvidedExtension("pg_trgm", true));

        /** What every PostgreSQL database stored before records stored their extensions was made with: FROZEN. */
        static final List<String> UNSTORED_POSTGRES_EXTENSIONS = List.of("vector");

        /**
         * sh -c body; $1 user, $2 database, then the extensions to leave out where this pg_dump can; the password via
         * {@link #dumpEnv}.
         */
        static final String POSTGRES_DUMP_SCRIPT = "u=\"$1\"; db=\"$2\"; shift 2\n"
            + "if pg_dump --help 2>/dev/null | grep -q -e --exclude-extension; then\n"
            + "for e do set -- \"$@\" \"--exclude-extension=$e\"; shift; done\n"
            + "else set --; fi\n"
            + "exec pg_dump --no-owner --no-acl --clean --if-exists \"$@\" -U \"$u\" -d \"$db\"";

        /** What {@link #POSTGRES_EXTENSIONS_SCRIPT} exits with when the engine could not be asked which it offers. */
        public static final int EXTENSIONS_UNASKED_EXIT = 64;

        /**
         * sh body; $1 root user, $2 database, then the extensions to make. Each the image offers and the database
         * lacks is made by the root, which then owns it; one question per extension and deploy when there is nothing
         * to make. The first make that fails ends the script with psql's exit.
         *
         * AIDEV-NOTE: no tenant role is ever made a superuser, not even for one transaction: on a shared engine that
         * role would be superuser of an engine other tenants' databases live on, and a failure between two statements
         * would leave it so. The database's own user uses the extension without owning it (measured, see
         * newDatabaseExtensions).
         */
        static final String POSTGRES_EXTENSIONS_SCRIPT = extensionsLoop(2);

        /**
         * @param fixed how many positional parameters come before the extensions' names, the first two the root user
         *              and the database
         * @return the sh body making the extensions {@link #POSTGRES_EXTENSIONS_SCRIPT} describes
         */
        private static String extensionsLoop(int fixed) {
            return "r=\"$1\"; d=\"$2\"; shift " + fixed + "\n"
                + "for e do\n"
                + "a=$(psql -v ON_ERROR_STOP=1 -U \"$r\" -d \"$d\" -tAc \"SELECT (SELECT count(*) FROM"
                + " pg_available_extensions WHERE name = '$e') || ':' || (SELECT count(*) FROM pg_extension"
                + " WHERE extname = '$e')\") || exit " + EXTENSIONS_UNASKED_EXIT + "\n"
                + "if [ \"$a\" = 1:0 ]; then\n"
                + "psql -v ON_ERROR_STOP=1 -U \"$r\" -d \"$d\" -c \"CREATE EXTENSION IF NOT EXISTS \\\"$e\\\"\""
                + " || exit $?\n"
                + "fi\n"
                + "done\n";
        }

        /**
         * sh -c body; $1 root user, $2 database, $3 user; PGPASSWORD + LOGICAL_PASSWORD via env. The role statement
         * reaches psql on stdin, never through {@code -c} (see {@link #MONGO_CREATE_SCRIPT}); {@code \$\$} keeps the
         * here-document from expanding the DO body's quote into the shell's pid.
         */
        static final String POSTGRES_CREATE_SCRIPT = "set -e\n"
            + "psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres <<HOHENHEIM_SQL\n"
            + "DO \\$\\$ BEGIN IF EXISTS (SELECT FROM pg_roles WHERE rolname = '$3')"
            + " THEN ALTER ROLE \"$3\" WITH LOGIN PASSWORD '$" + LOGICAL_PASSWORD + "';"
            + " ELSE CREATE ROLE \"$3\" WITH LOGIN PASSWORD '$" + LOGICAL_PASSWORD + "';"
            + " END IF; END \\$\\$;\n"
            + "HOHENHEIM_SQL\n"
            + "if [ \"$(psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres -tAc"
            + " \"SELECT 1 FROM pg_database WHERE datname = '$2'\")\" != 1 ]; then"
            + " psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres -c"
            + " \"CREATE DATABASE \\\"$2\\\" OWNER \\\"$3\\\"\"; fi\n"
            + "psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres -c \"REVOKE ALL ON DATABASE \\\"$2\\\""
            + " FROM PUBLIC\"\n"
            + extensionsLoop(3);

        /**
         * sh -c body; $1 root user. Revokes PUBLIC's CONNECT and TEMPORARY on every database
         * of the engine but template0 and the {@code postgres} maintenance database, and
         * PUBLIC's CREATE on that maintenance database's public schema.
         *
         * AIDEV-NOTE: CONNECT is granted to PUBLIC on every new Postgres database, so on a
         * SHARED engine every tenant role could log into every other tenant's database
         * (and into template1, where an old image's public-schema CREATE would plant
         * objects in every FUTURE database). The owner keeps its implicit rights and the
         * superuser needs none. Idempotent, and engine-wide on purpose: it is the repair for
         * every database created before 2026-09-23 as much as the guard for new ones.
         *
         * AIDEV-NOTE: {@code postgres} stays connectable ON PURPOSE: client tooling (a
         * framework's "does my database exist" probe) dials the maintenance database, and it
         * holds no tenant data. What made it dangerous on a pre-15 image is PUBLIC's CREATE
         * on its public schema, and that is what is revoked there instead.
         */
        static final String POSTGRES_ISOLATE_SCRIPT = "set -e; stmts=$(psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres"
            + " -tAc \"SELECT"
            + " format('REVOKE ALL ON DATABASE %I FROM PUBLIC;', datname) FROM pg_database WHERE"
            + " datname NOT IN ('template0', 'postgres') ORDER BY datname\"); printf '%s\\n' \"$stmts\""
            + " | psql -v ON_ERROR_STOP=1 -q -U \"$1\" -d postgres; psql -v ON_ERROR_STOP=1 -q -U"
            + " \"$1\" -d postgres -c \"REVOKE CREATE ON SCHEMA public FROM PUBLIC\"";

        /** The SQL condition on {@code pg_namespace n} that keeps a database's own schemas, never the system ones. */
        static final String POSTGRES_OWN_NAMESPACE = "n.nspname NOT IN ('pg_catalog', 'information_schema')"
            + " AND n.nspname NOT LIKE 'pg\\_%'";

        /** The names of {@link #POSTGRES_EXTENSIONS} as an SQL list. */
        private static final String POSTGRES_PROVIDED_NAMES = String.join(", ", POSTGRES_EXTENSIONS.stream()
            .map(extension -> "'" + extension.name() + "'").toList());

        /**
         * The SQL condition, a format pattern of the object's catalog and the expression of its oid, that keeps an
         * object a database holds of its own: never one internal to another (an implicit array type, a relation's
         * row type), nor a member of an extension Hohenheim provides ({@link #POSTGRES_EXTENSIONS}).
         *
         * AIDEV-NOTE: a provided extension is the engine's, made by its root in every new database (pg_trgm alone made
         * a new database on postgres:17-alpine count 34 objects, Daystrom 2026-12-07): it and its members count as
         * nothing, also where the tenant made it itself (pg_trgm is trusted, so a database's owner can). An extension
         * Hohenheim does not provide (hstore) counts, members and all, as the tenant's, but for its array types: an
         * implicit array type is internal to its element and counts as part of it, also where the catalog lists it as
         * an extension's member too (hstore's _hstore and _ghstore on postgres:17-alpine, 2026-12-07).
         */
        static final String POSTGRES_OWN_OBJECT = "NOT EXISTS (SELECT FROM pg_depend d WHERE"
            + " d.classid = '%s'::regclass AND d.objid = %s AND (d.deptype = 'i' OR d.deptype = 'e'"
            + " AND d.refclassid = 'pg_extension'::regclass AND d.refobjid IN (SELECT x.oid FROM pg_extension x"
            + " WHERE x.extname IN (" + POSTGRES_PROVIDED_NAMES + "))))";

        /** {@link #POSTGRES_OWN_OBJECT} of relation {@code c}, routine {@code p}, type {@code t} and schema {@code n}. */
        private static final String POSTGRES_OWN_RELATION = POSTGRES_OWN_OBJECT.formatted("pg_class", "c.oid");
        private static final String POSTGRES_OWN_ROUTINE = POSTGRES_OWN_OBJECT.formatted("pg_proc", "p.oid");
        private static final String POSTGRES_OWN_TYPE = POSTGRES_OWN_OBJECT.formatted("pg_type", "t.oid");
        private static final String POSTGRES_OWN_SCHEMA = POSTGRES_OWN_OBJECT.formatted("pg_namespace", "n.oid");

        /**
         * The SQL condition, a format pattern of the object's catalog, the expression of its oid and that of its
         * owner, that spares a member of any extension when the engine's root ({@code $1}) owns it.
         *
         * AIDEV-NOTE: an extension the tenant made itself (hstore, citext, pgcrypto: trusted, so a database's owner may
         * make it) has its members owned by the bootstrap superuser, the engine's root, never by the tenant
         * (PostgreSQL's CREATE EXTENSION), so the move's ownership check refused every database carrying one onto a
         * shared engine. Such a member was made by the extension, not handed to another tenant's role: the check
         * counts it no more. Only the root's: a member another role owns still counts.
         */
        static final String POSTGRES_ROOTS_MEMBER = "NOT (%3$s = (SELECT oid FROM pg_roles WHERE rolname = '$1')"
            + " AND EXISTS (SELECT FROM pg_depend m WHERE m.classid = '%1$s'::regclass AND m.objid = %2$s"
            + " AND m.deptype = 'e' AND m.refclassid = 'pg_extension'::regclass))";

        /**
         * sh -c body; $1 root user, $2 database, $3 user. Prints how many relations, functions, types and schemas of
         * its own ({@link #POSTGRES_OWN_OBJECT}) the user does NOT own, an extension's member the root owns aside
         * ({@link #POSTGRES_ROOTS_MEMBER}); prints nothing when the role does not exist.
         */
        static final String POSTGRES_FOREIGN_OWNER_SCRIPT = "exec psql -v ON_ERROR_STOP=1 -U \"$1\" -d \"$2\" -tAc"
            + " \"SELECT (SELECT count(*) FROM"
            + " pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE " + POSTGRES_OWN_NAMESPACE
            + " AND " + POSTGRES_OWN_RELATION + " AND "
            + POSTGRES_ROOTS_MEMBER.formatted("pg_class", "c.oid", "c.relowner")
            + " AND c.relowner <> r.oid) + (SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
            + " WHERE " + POSTGRES_OWN_NAMESPACE + " AND " + POSTGRES_OWN_ROUTINE + " AND "
            + POSTGRES_ROOTS_MEMBER.formatted("pg_proc", "p.oid", "p.proowner")
            + " AND p.proowner <> r.oid) + (SELECT count(*) FROM pg_type t JOIN"
            + " pg_namespace n ON n.oid = t.typnamespace WHERE " + POSTGRES_OWN_NAMESPACE + " AND " + POSTGRES_OWN_TYPE
            + " AND " + POSTGRES_ROOTS_MEMBER.formatted("pg_type", "t.oid", "t.typowner")
            + " AND t.typowner <> r.oid) + (SELECT count(*) FROM"
            + " pg_namespace n WHERE n.nspname NOT IN ('pg_catalog', 'information_schema', 'public')"
            + " AND n.nspname NOT LIKE 'pg\\_%' AND " + POSTGRES_OWN_SCHEMA + " AND "
            + POSTGRES_ROOTS_MEMBER.formatted("pg_namespace", "n.oid", "n.nspowner") + " AND n.nspowner <> r.oid)"
            + " FROM pg_roles r WHERE r.rolname = '$3'\"";

        /** sh -c body; $1 root user, $2 database, $3 user, $4 drop data (1/0). */
        static final String POSTGRES_DROP_SCRIPT = "set -e;"
            + " if [ \"$4\" = 1 ]; then"
            + " psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres -c"
            + " \"DROP DATABASE IF EXISTS \\\"$2\\\" WITH (FORCE)\";"
            + " psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres -c \"DROP ROLE IF EXISTS \\\"$3\\\"\";"
            + " else psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres -c"
            + " \"DO \\$\\$ BEGIN IF EXISTS (SELECT FROM pg_roles WHERE rolname = '$3')"
            + " THEN ALTER ROLE \\\"$3\\\" NOLOGIN; END IF; END \\$\\$;\"; fi";

        /**
         * sh -c body; $1 root user, $2 database. A header line, then one "table count md5" line per table; the listing
         * is read whole first, so a failing listing fails the script instead of feeding the second client nothing.
         *
         * AIDEV-NOTE: each statement ends in its own semicolon: psql reads lines without one as ONE statement, so a
         * database of two tables failed with a syntax error and could not move (found 2026-12-04).
         */
        static final String POSTGRES_FINGERPRINT_SCRIPT = "set -e;"
            + " export PGOPTIONS='-c extra_float_digits=3 -c TimeZone=UTC -c DateStyle=ISO,YMD"
            + " -c IntervalStyle=postgres -c bytea_output=hex -c lc_monetary=C';"
            + " stmts=$(psql -v ON_ERROR_STOP=1 -U \"$1\" -d \"$2\" -tA -c"
            + " \"SELECT format('SELECT %L || '' '' || count(*) || '' '' ||"
            + " coalesce(md5(string_agg(t::text, ''|'' ORDER BY t::text)), ''empty'') FROM %I.%I t;',"
            + " c.relname, n.nspname, c.relname) FROM pg_class c JOIN pg_namespace n"
            + " ON n.oid = c.relnamespace WHERE c.relkind = 'r' AND n.nspname NOT IN"
            + " ('pg_catalog', 'information_schema') ORDER BY 1\"); echo hohenheim-fingerprint;"
            + " if [ -n \"$stmts\" ]; then printf '%s\\n' \"$stmts\" | psql -v ON_ERROR_STOP=1 -U \"$1\" -d \"$2\" -tA;"
            + " fi";

        /**
         * sh -c body; $1 root user, $2 database. Prints how many objects of its own ({@link #POSTGRES_OWN_OBJECT})
         * the database holds beyond what a new one carries (the public schema, plpgsql and the extensions Hohenheim
         * provides), or {@code absent} when it does not exist.
         */
        static final String POSTGRES_OBJECTS_SCRIPT = "set -e;"
            + " if [ \"$(psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres -tAc"
            + " \"SELECT 1 FROM pg_database WHERE datname = '$2'\")\" != 1 ]; then echo absent; else"
            + " exec psql -v ON_ERROR_STOP=1 -U \"$1\" -d \"$2\" -tAc \"SELECT"
            + " (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE "
            + POSTGRES_OWN_NAMESPACE + " AND " + POSTGRES_OWN_RELATION + ")"
            + " + (SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace WHERE "
            + POSTGRES_OWN_NAMESPACE + " AND " + POSTGRES_OWN_ROUTINE + ")"
            + " + (SELECT count(*) FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace WHERE "
            + POSTGRES_OWN_NAMESPACE + " AND " + POSTGRES_OWN_TYPE + ")"
            + " + (SELECT count(*) FROM pg_namespace n WHERE " + POSTGRES_OWN_NAMESPACE + " AND n.nspname <> 'public'"
            + " AND " + POSTGRES_OWN_SCHEMA + ")"
            + " + (SELECT count(*) FROM pg_largeobject_metadata)"
            + " + (SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql' AND extname NOT IN ("
            + POSTGRES_PROVIDED_NAMES + "))"
            + " + (SELECT count(*) FROM pg_event_trigger)"
            + " + (SELECT count(*) FROM pg_foreign_server)"
            + " + (SELECT count(*) FROM pg_publication)\"; fi";

        /** sh -c body; $1 root user, $2 database, $3 user. Prints how many databases and roles carry the names. */
        static final String POSTGRES_PRESENCE_SCRIPT = "exec psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres -tAc"
            + " \"SELECT (SELECT count(*) FROM pg_database WHERE datname = '$2') || ' ' || (SELECT count(*) FROM"
            + " pg_roles WHERE rolname = '$3')\"";

        /**
         * The EVAL body digesting one logical database: per key, sorted, a sha1 of its name, type, an {@code x} when it
         * expires and its value, each part length-prefixed; then a sha1 of those. Holds no single quote, as it is
         * quoted for sh.
         */
        static final String REDIS_DIGEST_LUA = "local function e(s) return #s .. \":\" .. s end"
            + " local function l(t) local o = {} for i = 1, #t do o[i] = e(t[i]) end return table.concat(o) end"
            + " local keys = redis.call(\"KEYS\", \"*\") table.sort(keys) local sums = {}"
            + " for i = 1, #keys do local k = keys[i] local t = redis.call(\"TYPE\", k).ok local v"
            + " if t == \"string\" then v = e(redis.call(\"GET\", k))"
            + " elseif t == \"list\" then v = l(redis.call(\"LRANGE\", k, 0, -1))"
            + " elseif t == \"set\" then local m = redis.call(\"SMEMBERS\", k) table.sort(m) v = l(m)"
            + " elseif t == \"zset\" then v = l(redis.call(\"ZRANGE\", k, 0, -1, \"WITHSCORES\"))"
            + " elseif t == \"hash\" then local h = redis.call(\"HGETALL\", k) local f = {}"
            + " for j = 1, #h, 2 do f[#f + 1] = e(h[j]) .. e(h[j + 1]) end table.sort(f) v = table.concat(f)"
            + " elseif t == \"stream\" then local s = redis.call(\"XRANGE\", k, \"-\", \"+\") local o = {}"
            + " for j = 1, #s do o[j] = e(s[j][1]) .. l(s[j][2]) end v = table.concat(o)"
            + " else return redis.error_reply(\"ERR hohenheim: no fingerprint of key type \" .. t) end"
            + " local x = \"-\" if redis.call(\"PTTL\", k) > 0 then x = \"x\" end"
            + " sums[i] = redis.sha1hex(e(k) .. e(t) .. x .. v) end"
            + " return redis.sha1hex(table.concat(sums))";

        /**
         * sh -c body; $1 port; REDISCLI_AUTH via env. A header line, then one "dbN keys=K sha1=H" line per logical
         * database holding keys, H its digest ({@link #REDIS_DIGEST_LUA}).
         *
         * AIDEV-NOTE: redis-cli exits zero on an error reply (NOAUTH, a script error), so the one success is a reply
         * carrying the keyspace section, and of each digest forty hex digits.
         */
        static final String REDIS_FINGERPRINT_SCRIPT = "lua='" + REDIS_DIGEST_LUA + "'\n"
            + "out=$(redis-cli -p \"$1\" --no-auth-warning INFO keyspace 2>&1)"
            + " || { printf '%s\\n' \"$out\" >&2; exit 1; }\n"
            + "case \"$out\" in *'# Keyspace'*) ;; *) printf '%s\\n' \"$out\" >&2; exit 1 ;; esac\n"
            + "echo hohenheim-fingerprint\n"
            + "for db in $(printf '%s\\n' \"$out\" | tr -d '\\r'"
            + " | sed -n 's/^db\\([0-9]*\\):keys=\\([0-9]*\\),.*/\\1:\\2/p'); do\n"
            + "  sum=$(redis-cli -p \"$1\" -n \"${db%%:*}\" --no-auth-warning EVAL \"$lua\" 0 2>&1)"
            + " || { printf '%s\\n' \"$sum\" >&2; exit 1; }\n"
            + "  sum=$(printf '%s' \"$sum\" | tr -d '\\r\\n')\n"
            + "  case \"$sum\" in *[!0-9a-f]*|'') printf '%s\\n' \"$sum\" >&2; exit 1 ;; esac\n"
            + "  [ ${#sum} -eq 40 ] || { printf '%s\\n' \"$sum\" >&2; exit 1; }\n"
            + "  echo \"db${db%%:*} keys=${db#*:} sha1=$sum\"\n"
            + "done";

        /** sh -c body; $1 port, $2 root user, $3 database. Prints the database's data and index bytes. */
        static final String MONGO_SIZE_SCRIPT = mongoRootScript(
            "var s = db.getSiblingDB('$3').runCommand({dbStats: 1});"
                + " if (!s || s.ok != 1) {"
                + " throw new Error('hohenheim: dbStats failed: ' + (s && (s.errmsg || s.code))); }"
                + " " + mongoAnswer("Math.round(Number(s.dataSize) + Number(s.indexSize))"));

        /**
         * sh -c body; $1 root user, $2 database. Analyzes each base table, then prints the data and index bytes of the
         * database's tables.
         *
         * AIDEV-NOTE: information_schema's data_length is the table's last statistics, which MySQL 8 caches for a day
         * and InnoDB refreshes in the background: unanalyzed, a table just loaded answered one 16 KiB page. ANALYZE
         * TABLE refreshes both and reads no row. The table names are built and quoted in SQL and reach the second
         * client as data on stdin, as in the fingerprint script.
         */
        static final String MYSQL_SIZE_SCRIPT = MYSQL_PROGRAMS
            + "set -e; stmts=$(\"$client\" -u \"$1\" -N -B -r -e \"SELECT"
            + " CONCAT('ANALYZE TABLE \\`', REPLACE(table_schema, '\\`', '\\`\\`'), '\\`.\\`', REPLACE(table_name,"
            + " '\\`', '\\`\\`'), '\\`;') FROM information_schema.tables WHERE table_schema = '$2' AND"
            + " table_type = 'BASE TABLE'\"); if [ -n \"$stmts\" ]; then printf '%s\\n' \"$stmts\""
            + " | \"$client\" -u \"$1\" -N -B >/dev/null; fi; exec \"$client\" -u \"$1\" -N -B"
            + " -e \"SELECT COALESCE(SUM(data_length"
            + " + index_length), 0) FROM information_schema.tables WHERE table_schema = '$2'\"";

        /** sh -c body; $1 root user, $2 database. Prints the database's size in bytes. */
        static final String POSTGRES_SIZE_SCRIPT = "exec psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres -tAc"
            + " \"SELECT pg_database_size('$2')\"";

        /** Lower case; "too many connections" that is not PostgreSQL's "for role" or "for database". */
        private static final Pattern MYSQL_NONE_FREE = Pattern.compile("too many connections(?! for (role|database))");

        /** sh -c body; $1 root user. The limit, what is kept for administrators and the cache in MB, then each user's. */
        static final String POSTGRES_CONNECTIONS_SCRIPT = "exec psql -v ON_ERROR_STOP=1 -U \"$1\" -d postgres -tA"
            + " -F ' ' -c \"SELECT current_setting('max_connections')::int,"
            + " current_setting('superuser_reserved_connections')::int"
            + " + COALESCE(current_setting('reserved_connections', true), '0')::int,"
            + " pg_size_bytes(current_setting('shared_buffers')) / 1048576\""
            + " -c \"SELECT usename, COUNT(*) FROM pg_stat_activity WHERE backend_type = 'client backend'"
            + " AND pid <> pg_backend_pid() GROUP BY usename ORDER BY 2 DESC, 1\"";

        /**
         * sh -c body; $1 root user, MYSQL_PWD via env. As {@link #POSTGRES_CONNECTIONS_SCRIPT}: the one connection
         * kept for an administrator comes on top of the limit, so none is taken from it.
         */
        static final String MYSQL_CONNECTIONS_SCRIPT = MYSQL_PROGRAMS
            + "exec \"$client\" -u \"$1\" -N -B -e \"SELECT CONCAT(@@global.max_connections, ' 0');"
            + " SELECT CONCAT(USER, ' ', COUNT(*)) FROM information_schema.PROCESSLIST"
            + " WHERE ID <> CONNECTION_ID() AND COMMAND <> 'Daemon' AND USER NOT IN ('event_scheduler', 'system user')"
            + " GROUP BY USER ORDER BY COUNT(*) DESC, USER\"";

        /** sh -c body; $1 port; REDISCLI_AUTH via env. Prints the server's used memory in bytes. */
        static final String REDIS_SIZE_SCRIPT = "out=$(redis-cli -p \"$1\" --no-auth-warning INFO memory 2>&1)"
            + " || { printf '%s\\n' \"$out\" >&2; exit 1; }\n"
            + "case \"$out\" in *'used_memory:'*) ;; *) printf '%s\\n' \"$out\" >&2; exit 1 ;; esac\n"
            + "printf '%s\\n' \"$out\" | tr -d '\\r' | sed -n 's/^used_memory:\\([0-9]*\\)$/\\1/p'";

        /**
         * {@code sh -c} body: $1 = port, $2 = user; picks whichever shell the image has and prints the ping's ok, only
         * from a server that enforces authorization (the image's init server runs without it).
         */
        static final String MONGO_READY_SCRIPT = mongoRootScript(
            "var hohenheimSecurity = db.adminCommand({ getCmdLineOpts: 1 }).parsed.security;"
                + " if (!hohenheimSecurity || hohenheimSecurity.authorization !== 'enabled') {"
                + " throw new Error('hohenheim: the init server answered, not the server enforcing authorization'); } "
                + mongoAnswer("db.getSiblingDB('admin').runCommand({ ping: 1 }).ok"));

        /**
         * The STDOUT text a successful readiness probe must contain, or null when this
         * engine's probe reports honestly through its exit code alone.
         *
         * AIDEV-NOTE: redis is the trap this exists for. {@code redis-cli} exits ZERO
         * while printing {@code NOAUTH Authentication required.} to stdout, so an
         * exit-code-only probe passes against a server that answered nothing -- and the
         * old docblock here claimed the opposite ("redis-cli exits non-zero on a NOAUTH
         * error reply"). Measured against redis:7-alpine, it does not. The probe now
         * demands the POSITIVE anchor {@code PONG}.
         */
        @Nullable String readyStdoutContains() {
            return this == REDIS ? "PONG" : null;
        }
    }

    /** Connection details for a provisioned database. */
    public record Connection(Engine engine, String host, int port,
                             String user, String password, String database) {}

    /**
     * Live container state for a managed database, plus the published host port when
     * running and whether the ENGINE inside that container is still alive.
     *
     * AIDEV-NOTE: {@code running()} deliberately still means "the container runs". The
     * OOM case is a second question ({@link WorkloadLiveness}) precisely because a
     * container whose engine was OOM-killed answers "running" to every daemon while
     * refusing every connection -- that gap is what {@link #workloadDead()} names.
     */
    public record LiveStatus(ContainerState state, Integer port, WorkloadLiveness liveness) {

        public LiveStatus(ContainerState state, Integer port) {
            this(state, port, state == ContainerState.RUNNING
                ? WorkloadLiveness.SERVING : WorkloadLiveness.UNKNOWN);
        }

        public boolean running() {
            return state == ContainerState.RUNNING;
        }

        /** The container runs but the kernel killed the engine inside it. */
        public boolean workloadDead() {
            return running() && liveness == WorkloadLiveness.WORKLOAD_DEAD;
        }
    }

    /**
     * The engine a database record declares.
     *
     * @throws IllegalArgumentException naming the token when it matches no known engine
     */
    public static @NonNull Engine engineOf(@NonNull Row database) {
        String token = database.get(DatabaseModel.ENGINE);
        Engine engine = Engine.forToken(token);
        if (engine == null) {
            throw new IllegalArgumentException("Unknown database engine token: " + token);
        }
        return engine;
    }

    private final DockerClient docker;

    /** @param docker a client aimed at the host the engine container runs on */
    public ManagedDatabase(DockerClient docker) {
        this.docker = docker;
    }

    /**
     * Back up a running database by running the engine's dump tool inside its container,
     * returning the dump as text (SQL for Postgres/MySQL). The whole dump is held in memory,
     * so this is a small-payload convenience -- every production lane goes through
     * {@link #backupToFile}, which streams.
     *
     * @param handle the engine container's handle (the instance handle)
     * @throws IOException                   if the dump command exits non-zero
     * @throws UnsupportedOperationException if the engine has no text dump (Redis/Mongo)
     */
    public String backup(String handle, Engine engine, String user, String password,
                         String database) throws IOException {
        DockerClient.ExecResult result = docker.exec(handle,
            engine.dumpCommand(user, database), engine.dumpEnv(password), DockerClient.LONG_OP_TIMEOUT_MS);
        if (result.exitCode() != 0) {
            throw new IOException("Database backup of '" + handle + "' failed (exit "
                + result.exitCode() + ")");
        }
        return result.stdout();
    }

    /** The setting's bound on one dump ({@link DumpBound#SETTING}), judged on the bytes written ({@link DumpForm}). */
    static long maxDumpBytes() {
        return HohenheimSettings.positiveMbAsBytes(HohenheimSettings.Database.MAX_DUMP_MB);
    }

    /**
     * What bounds one dump's size besides the room of its disk, which bounds every dump ({@link ReservedDiskOutput}).
     *
     * AIDEV-NOTE: found on Feeny 2026-12-05: a database grown past {@code database.max_dump_mb} had no nightly backup
     * at all, while the setting exists to bound what a person takes away or brings, and the disk and storage rooms
     * already keep a backup from filling either (DatabaseBackups). A move's dump keeps the setting: a refused move
     * leaves its database as it was, on its own engine.
     */
    public enum DumpBound {

        /** {@code database.max_dump_mb}: a download, a move's or a carried database's dump. */
        SETTING,

        /** The room of its disk and of its storage alone: a backup Hohenheim keeps on a storage. */
        ROOM;

        /** @return the most bytes the dump may hold */
        long bytes() {
            return switch (this) {
                case SETTING -> maxDumpBytes();
                case ROOM -> Long.MAX_VALUE;
            };
        }
    }

    /**
     * What a load that fails part way leaves of its database ({@link Engine#failedLoad}), with the words a failed
     * in-place restore says it in.
     */
    public enum FailedLoad {

        /** One transaction: the database is as it was. */
        ROLLED_BACK("database_restore_failed_unchanged_detail", false),

        /** Each table or collection the load reached was dropped first and may be empty or partly loaded. */
        DROPPED_AS_LOADED("database_restore_failed_dropped_detail", true),

        /** Possibly a mix of the backup and the previous contents: an engine this build does not know. */
        MIXED("database_restore_failed_mixed_detail", true),

        /** Its previous data or the whole backup, as the failure's own words say. */
        SWAPPED_WHOLE("database_restore_failed_swap_detail", true);

        private final @NonNull String wordsKey;
        private final boolean namesPreRestoreDump;

        FailedLoad(@NonNull String wordsKey, boolean namesPreRestoreDump) {
            this.wordsKey = wordsKey;
            this.namesPreRestoreDump = namesPreRestoreDump;
        }

        /** @return the violations key of a failed in-place restore that left this */
        public @NonNull String wordsKey() {
            return this.wordsKey;
        }

        /** @return whether its words name the pre-restore dump to recover from ({@code before}, {@code dump}) */
        public boolean namesPreRestoreDump() {
            return this.namesPreRestoreDump;
        }
    }

    /**
     * A dump whose tool ended before it finished without a word on its errors: its engine went away under it, as it
     * does while it is restarted or made again (R10 Q5, "failed (exit 128): ").
     *
     * AIDEV-NOTE: its message is the diagnostic, for the log; the reader is told in words where the record serving it
     * is known (DatabaseBackups.dumpEnded), never the exit code.
     */
    public static final class DumpEnded extends IOException {

        public DumpEnded(@NonNull String handle, int exit) {
            super("Database backup of '" + handle + "' ended with exit " + exit + " and said nothing");
        }
    }

    /**
     * Refuse a plain RDB that already exists inside the container when it is over the cap, BEFORE fetching it:
     * copying it only to delete it at the cap is the wrong way to learn the number to set.
     */
    private void requireUnderCap(String handle, String containerPath, long capBytes) throws IOException {
        DockerClient.ExecResult stat = docker.exec(handle,
            List.of("stat", "-c", "%s", containerPath));
        if (stat.exitCode() != 0) {
            throw new IOException("Could not size the dump in '" + handle + "' before fetching"
                + " it (exit " + stat.exitCode() + ")");
        }
        long bytes;
        try {
            bytes = Long.parseLong(stat.stdout().trim());
        } catch (NumberFormatException e) {
            throw new IOException("Could not size the dump in '" + handle + "': invalid byte count");
        }
        if (bytes > capBytes) {
            throw DumpOverCap.sized(handle, bytes, capBytes);
        }
    }

    /**
     * Back up any engine to a plain file under {@code database.max_dump_mb}, streamed end to end.
     *
     * @throws IOException naming {@code database.max_dump_mb} when the written bytes pass the setting's bound
     */
    // AIDEV-NOTE: SQL text dumps and mongodump archives go exec-stdout to disk, a Redis RDB goes archive-API to disk --
    // controller heap never holds a dump (the 2026-08-31 nightly OOM class) -- through DumpForm.writeFile, so a sealed
    // dump never lands plain and a failed or over-cap dump leaves no file. An RDB must land in the container's
    // writable layer (/tmp), not on a mount: the Docker archive API (readArchiveFile) cannot read files inside a
    // tmpfs (or volume) mount. So redis dumps via `--rdb` (not SAVE, which writes to the /data mount) into a PRIVATE
    // directory of its own, see privateDumpDirectory. Mongo's private directory holds only its credentials file.
    public void backupToFile(String handle, Engine engine, String user, String password,
                             String database, Path target) throws IOException {
        backupToFile(handle, engine, user, password, database, target, DumpBound.SETTING, DumpForm.PLAIN);
    }

    /**
     * {@link #backupToFile(String, Engine, String, String, String, Path)} under {@code bound}, written in
     * {@code form}.
     *
     * @throws IOException naming {@code database.max_dump_mb} when the written bytes pass the setting's bound
     */
    public void backupToFile(String handle, Engine engine, String user, String password,
                             String database, Path target, @NonNull DumpBound bound, @NonNull DumpForm form)
            throws IOException {
        switch (engine) {
            case POSTGRES, MYSQL -> form.writeFile(target, handle, bound, plain -> {
                DockerClient.ExecStreamResult result = docker.execStreamed(handle,
                    engine.dumpCommand(user, database), engine.dumpEnv(password), plain, Long.MAX_VALUE);
                if (result.exitCode() != 0 && result.stderr().isBlank()) {
                    throw new DumpEnded(handle, result.exitCode());
                }
                if (result.exitCode() != 0) {
                    throw new IOException("Database backup of '" + handle + "' failed (exit "
                        + result.exitCode() + ")");
                }
            });
            case REDIS -> {
                String directory = privateDumpDirectory(handle);
                try {
                    String rdbPath = directory + "/dump.rdb";
                    DockerClient.ExecResult save = docker.exec(handle,
                        List.of("redis-cli", "--rdb", rdbPath), engine.readyEnv(password),
                        DockerClient.LONG_OP_TIMEOUT_MS);
                    if (save.exitCode() != 0) {
                        throw new IOException("redis dump failed for '" + handle + "' (exit " + save.exitCode() + ")");
                    }
                    if (form instanceof DumpForm.Plain) {
                        // Its written bytes are the RDB's own: an RDB over the bound is refused before it is fetched.
                        requireUnderCap(handle, rdbPath, bound.bytes());
                    }
                    // The exit code alone is a liar: redis-cli has shipped exit 0 while writing an error line
                    // (NOAUTH) into the dump file. The restore path checks the RDB magic; a backup that would fail
                    // that check is not a backup and must fail NOW, at capture, not months later at restore.
                    form.writeFile(target, handle, bound, plain -> docker.readArchiveFile(handle, rdbPath,
                        Long.MAX_VALUE, in -> {
                            byte[] header = in.readNBytes(REDIS_RDB_MAGIC.length());
                            requireRdbMagic(header, "redis dump of '" + handle + "' (redis-cli exited 0 but"
                                + " produced no RDB; an error reply such as NOAUTH may have landed in the dump file)");
                            plain.write(header);
                            return in.transferTo(plain);
                        }));
                } finally {
                    removeDumpDirectory(handle, directory);
                }
            }
            case MONGO -> {
                String directory = privateDumpDirectory(handle);
                try {
                    form.writeFile(target, handle, bound, plain -> {
                        DockerClient.ExecStreamResult result = docker.execStreamed(handle,
                            engine.mongoDumpCommand(directory, user, database), engine.dumpEnv(password), plain,
                            Long.MAX_VALUE);
                        if (result.exitCode() != 0) {
                            throw new IOException("mongodump failed for '" + handle + "' (exit "
                                + result.exitCode() + ")");
                        }
                    });
                } finally {
                    removeDumpDirectory(handle, directory);
                }
            }
        }
    }

    /**
     * Create a fresh 0700 directory under the container's /tmp for ONE binary dump.
     *
     * AIDEV-NOTE: the dump used to go to one FIXED path per engine
     * ({@code /tmp/hohenheim-dump.rdb}, {@code /tmp/hohenheim-dump.archive}) and was never
     * removed. On a shared engine two overlapping dumps -- the nightly run and a tenant's
     * download -- then wrote the same file, and the later fetch handed tenant A the archive
     * of tenant B; the last dump also sat in /tmp until the container was replaced. A
     * random name makes the paths disjoint, mkdir refuses a name that already exists, and
     * the caller removes the directory in a finally block.
     *
     * @return the directory's absolute path inside the container
     */
    private String privateDumpDirectory(String handle) throws IOException {
        String directory = "/tmp/hohenheim-dump-" + SecureTokens.randomToken(12);
        DockerClient.ExecResult made = docker.exec(handle, List.of("mkdir", "-m", "700", directory));
        if (made.exitCode() != 0) {
            throw new IOException("Could not create a private dump directory in '" + handle + "' (exit "
                + made.exitCode() + ")");
        }
        return directory;
    }

    /**
     * The fixed paths dumps used before they got a private directory each: a production
     * engine container may still hold the last tenant dump there.
     */
    private static final List<String> LEGACY_DUMP_PATHS =
        List.of("/tmp/hohenheim-dump.rdb", "/tmp/hohenheim-dump.archive");

    /**
     * Best-effort removal of a dump directory, and of the legacy fixed dump paths an
     * engine may still carry from before: the dump's own outcome is what the caller
     * reports, and a leftover is logged by name rather than masking it.
     */
    private void removeDumpDirectory(String handle, String directory) {
        List<String> command = new ArrayList<>(List.of("rm", "-rf", directory));
        command.addAll(LEGACY_DUMP_PATHS);
        try {
            DockerClient.ExecResult removed = docker.exec(handle, command, List.of(), DockerClient.LONG_OP_TIMEOUT_MS);
            if (removed.exitCode() != 0) {
                Blast.log("DB: could not remove dump directory", directory, "in", handle, "-",
                    removed.exitCode());
            }
        } catch (IOException | RuntimeException failed) {
            Blast.log("DB: could not remove dump directory", directory, "in", handle, "-",
                failed.getClass().getSimpleName());
        }
    }

    /**
     * Restore a text dump into a running database: upload it into the container and load it
     * with the engine's client. The dump must match the engine (e.g. {@code pg_dump} output for
     * Postgres). Restoring into a non-empty database may conflict; restore into a fresh one.
     *
     * @throws IOException if the upload or load command fails
     */
    public void restore(String handle, Engine engine, String user, String password,
                        String database, String dump) throws IOException {
        restoreFromFile(handle, engine, user, password, database,
            DumpSource.held(dump.getBytes(StandardCharsets.UTF_8)), null);
    }

    /**
     * Restore a dump into a running database, STREAMED: the source is piped into the
     * engine's own client over an exec's stdin (binary-safe, so it handles SQL text and
     * the Mongo archive alike), so neither the controller heap nor the container's
     * writable layer ever holds a copy of the dump, and a sealed source is never
     * decrypted onto a disk. Redis is restored by swapping its RDB and restarting the
     * container, the RDB streamed into the container as a one-entry archive.
     * @param ownerRole the role that must own what the restore creates (a shared record's
     *                  user), or null to restore as {@code user}; see
     *                  {@link Engine#restoreFromStdinCommand}
     * @return the recognised Mongo document tally, otherwise empty; client notices can quote arbitrary dump content
     * @throws UnsupportedOperationException for an ephemeral Redis (its tmpfs data dir is wiped
     *                                       by the restart the restore requires)
     */
    public @NonNull String restoreFromFile(String handle, Engine engine, String user, String password,
                                           String database, DumpSource source, @Nullable String ownerRole)
            throws IOException {
        if (engine == Engine.REDIS) {
            restoreRedis(handle, user, password, database, source);
            return "";
        }
        byte[] trailer = engine.restoreTrailer();
        // Resolve the command first so an unsupported engine fails before any byte moves.
        List<String> command = engine.restoreFromStdinCommand(user, database, source.size() + trailer.length,
            ownerRole, soleArchivedDatabase(engine, handle, source));
        DockerClient.ExecResult result;
        // The trailer is read only once the source reached its end: a source that fails first never commits.
        try (InputStream in = new SequenceInputStream(engine.loadInput(source.open()),
                new ByteArrayInputStream(trailer))) {
            result = docker.execWithStdin(handle, command, engine.restoreEnv(password), in);
        }
        // AIDEV-NOTE: a load killed for memory is named as such (EngineOutOfMemory), so the restore says which limit
        // to raise; a psql script error also establishes rollback.
        if (result.exitCode() != 0) {
            EngineOutOfMemory killed = EngineOutOfMemory.of(handle, result.exitCode(),
                result.exitCode() == EngineOutOfMemory.KILLED_EXIT ? inspectedOrNull(handle) : null);
            if (killed != null) {
                throw killed;
            }
            throw RestoreFailure.clientExit(handle, engine, result.exitCode());
        }
        // AIDEV-NOTE: a confirmed partial load is a failure even on exit zero, before extracting a tally.
        if (engine == Engine.MONGO && (MONGO_FAILED_DOCUMENTS.matcher(result.stderr()).find()
                || MONGO_FAILED_DOCUMENTS.matcher(result.stdout()).find())) {
            throw RestoreFailure.partialMongo(handle);
        }
        return engine == Engine.MONGO ? restoreTally(result.stderr()) : "";
    }

    private static final Pattern RESTORE_TALLY = Pattern.compile(
        "(?<![0-9])[0-9]{1,19} document\\(s\\) restored successfully\\. 0 document\\(s\\) failed to restore\\.\\s*\\z");

    /** @return only the count sentence, never the logger prefix or an arbitrary last line */
    static @NonNull String restoreTally(@NonNull String output) {
        var tally = RESTORE_TALLY.matcher(output);
        return tally.find() ? tally.group().stripTrailing() : "";
    }

    /** @return the container's inspection, null when the daemon cannot give it (the container is gone) */
    private @Nullable Map<String, Object> inspectedOrNull(String handle) {
        try {
            return docker.inspectContainer(handle);
        } catch (IOException unreadable) {
            return null;
        }
    }

    /**
     * @return the one database the dump's archive holds, null when it names none
     * @throws IOException when it holds several: a load into one database cannot honour them
     */
    private static @Nullable String soleArchivedDatabase(Engine engine, String handle, DumpSource source)
            throws IOException {
        Set<String> archived = engine.archivedDatabases(source);
        if (archived == null || archived.isEmpty()) {
            return null;
        }
        if (archived.size() > 1) {
            throw new IOException("Database restore of '" + handle + "' refused: the archive holds "
                + archived.size() + " databases, a load into one database takes one");
        }
        return archived.iterator().next();
    }

    /** ASCII magic at the start of every RDB file ("REDIS" + 4-digit version). */
    private static final String REDIS_RDB_MAGIC = "REDIS";

    /**
     * ONE magic check for both directions: capture asserts what it produced, restore
     * asserts what it was handed.
     *
     * @throws IOException naming {@code what} when the dump does not start with REDIS
     */
    static void requireRdbMagic(DumpSource dump, String what) throws IOException {
        try (var in = dump.open()) {
            requireRdbMagic(in.readNBytes(REDIS_RDB_MAGIC.length()), what);
        }
    }

    /** {@link #requireRdbMagic(DumpSource, String)} of a dump's first bytes. */
    private static void requireRdbMagic(byte[] header, String what) throws IOException {
        if (!REDIS_RDB_MAGIC.equals(new String(header, StandardCharsets.US_ASCII))) {
            throw new IOException("Not a redis RDB dump (missing REDIS magic): " + what);
        }
    }

    /** The name the backup is written under beside the data, which Redis never reads. */
    static final String RDB_INCOMING = "dump.rdb.new";

    /** The name the data Redis had is kept under while it starts on the backup. */
    static final String RDB_ASIDE = "dump.rdb.before-restore";

    /** The RDB the stock image loads at its start: its {@code dbfilename} in its {@code dir}. */
    static final String RDB_CURRENT = "dump.rdb";

    /**
     * sh -c body; $1 the RDB's bytes, $2 the data directory, the RDB on stdin: written beside the data as
     * {@link #RDB_INCOMING}, owner-only and the redis user's, removed again unless it holds exactly $1 bytes.
     */
    static final String REDIS_INTAKE_SCRIPT = "f=\"$2/" + RDB_INCOMING + "\"\n"
        + "rm -f \"$f\" || exit 1\n"
        + "umask 077\n"
        + "head -c \"$1\" > \"$f\" || { rm -f \"$f\"; exit 1; }\n"
        + "n=$(wc -c < \"$f\")\n"
        + "if [ \"$n\" -ne \"$1\" ]; then rm -f \"$f\"; printf 'hohenheim: took %s of %s bytes\\n' \"$n\" \"$1\" >&2;"
        + " exit 1; fi\n"
        + "if [ \"$(id -u)\" = 0 ] && id redis >/dev/null 2>&1; then chown redis \"$f\""
        + " || { rm -f \"$f\"; exit 1; }; fi";

    /**
     * sh -c body; $1 port, $2 the data directory; REDISCLI_AUTH via env. Switches autosave off (keeping what it was),
     * refuses while a background save runs, renames the data aside and the backup into its place, undoing each step
     * when a later one fails. Prints {@code aside} or {@code fresh} (no data file was there), then the autosave
     * setting it had. Exit 3: an earlier restore's {@link #RDB_ASIDE} is still there; nothing was touched.
     */
    static final String REDIS_SWAP_SCRIPT = "d=\"$2\"\n"
        + "if [ -e \"$d/" + RDB_ASIDE + "\" ]; then rm -f \"$d/" + RDB_INCOMING + "\"; exit 3; fi\n"
        + "undo() { redis-cli -p \"$1\" --no-auth-warning CONFIG SET save \"$prev\" >/dev/null 2>&1;"
        + " rm -f \"$d/" + RDB_INCOMING + "\"; }\n"
        + "prev=$(redis-cli -p \"$1\" --no-auth-warning CONFIG GET save 2>&1)\n"
        + "case \"$prev\" in save*) prev=$(printf '%s\\n' \"$prev\" | sed -n 2p) ;;"
        + " *) printf 'hohenheim: CONFIG GET save answered %s\\n' \"$prev\" >&2; rm -f \"$d/" + RDB_INCOMING + "\";"
        + " exit 1 ;; esac\n"
        + "out=$(redis-cli -p \"$1\" --no-auth-warning CONFIG SET save '' 2>&1)\n"
        + "[ \"$out\" = OK ] || { printf 'hohenheim: autosave stayed on: %s\\n' \"$out\" >&2; undo \"$1\"; exit 1; }\n"
        + "case \"$(redis-cli -p \"$1\" --no-auth-warning INFO persistence 2>&1)\" in *rdb_bgsave_in_progress:1*)"
        + " undo \"$1\"; echo 'hohenheim: a background save is running' >&2; exit 1 ;; esac\n"
        + "state=fresh\n"
        + "if [ -e \"$d/" + RDB_CURRENT + "\" ]; then mv -f \"$d/" + RDB_CURRENT + "\" \"$d/" + RDB_ASIDE + "\""
        + " || { undo \"$1\"; exit 1; }; state=aside; fi\n"
        + "if ! mv -f \"$d/" + RDB_INCOMING + "\" \"$d/" + RDB_CURRENT + "\"; then"
        + " if [ \"$state\" = aside ]; then mv -f \"$d/" + RDB_ASIDE + "\" \"$d/" + RDB_CURRENT + "\"; fi;"
        + " undo \"$1\"; exit 1; fi\n"
        + "printf '%s\\n%s\\n' \"$state\" \"$prev\"";

    /**
     * sh -c body; $1 port, $2 the data directory, $3 what {@link #REDIS_SWAP_SCRIPT} printed first, $4 the autosave
     * setting it kept; REDISCLI_AUTH via env. Puts the data Redis had back in place and its autosave on again.
     */
    static final String REDIS_PUT_BACK_SCRIPT = "d=\"$2\"\n"
        + "if [ \"$3\" = aside ]; then mv -f \"$d/" + RDB_ASIDE + "\" \"$d/" + RDB_CURRENT + "\" || exit 1;"
        + " else rm -f \"$d/" + RDB_CURRENT + "\" || exit 1; fi\n"
        + "out=$(redis-cli -p \"$1\" --no-auth-warning CONFIG SET save \"$4\" 2>&1)\n"
        + "[ \"$out\" = OK ] || { printf 'hohenheim: autosave not set back: %s\\n' \"$out\" >&2; exit 1; }";

    /**
     * Restores an RDB: Redis reads one only at its start, so the backup is streamed into the data volume beside the
     * data, renamed into place with the data renamed aside, and the server restarted around it.
     *
     * AIDEV-NOTE: nothing of the backup lands outside the data volume (no plaintext RDB in the container's /tmp), and
     * {@link #RDB_INCOMING} holds it only once all of it arrived: the source yields its last bytes only after its own
     * end was checked ({@link ExactLengthInput}: a sealed one's tag), so a backup that fails anywhere is removed before
     * anything is renamed and Redis keeps its data. Autosave is off from the swap until the restart (a scheduled
     * BGSAVE would write over the backup), SHUTDOWN NOSAVE is judged by the container stopping, and a Redis that did
     * not stop gets its data and autosave back. Only once the restarted Redis serves the backup is the data it had
     * ({@link #RDB_ASIDE}) removed; a Redis that does not start on the backup keeps it there, named in the failure.
     *
     * @throws RestoreFailure naming whether Redis kept its data, holds the backup, or keeps its data aside
     */
    private void restoreRedis(String handle, String user, String password, String database,
                              DumpSource source) throws IOException {
        requireRdbMagic(source, source.describe());
        String data = Engine.REDIS.dataPath(Engine.REDIS.imageOf(null));
        requirePersistentData(handle, data);
        String port = String.valueOf(Engine.REDIS.port);
        List<String> auth = Engine.REDIS.readyEnv(password);

        // 1. The backup into the data volume beside the data, under a name Redis never reads.
        DockerClient.ExecResult intake;
        try (InputStream in = source.open()) {
            intake = docker.execWithStdin(handle, List.of("sh", "-c", REDIS_INTAKE_SCRIPT, "hohenheim-restore",
                Long.toString(source.size()), data), List.of(), in);
        } catch (IOException | RuntimeException failed) {
            this.removeIncoming(handle, data);
            throw RestoreFailure.redisNotTaken(handle, failed);
        }
        if (intake.exitCode() != 0) {
            this.removeIncoming(handle, data);
            throw RestoreFailure.redisNotTaken(handle, new IOException("the RDB was not written beside the data (exit "
                + intake.exitCode() + ")"));
        }

        // 2. Autosave off, the data aside, the backup in its place.
        DockerClient.ExecResult swap;
        try {
            swap = docker.exec(handle, List.of("sh", "-c", REDIS_SWAP_SCRIPT, "hohenheim-restore-swap", port, data),
                auth, DockerClient.LONG_OP_TIMEOUT_MS);
        } catch (IOException | RuntimeException unanswered) {
            // Whether the swap ran is unknown: the backup's file goes, the data files stay as they are.
            this.removeIncoming(handle, data);
            throw unanswered;
        }
        if (swap.exitCode() == 3) {
            throw RestoreFailure.redisAsideRemains(handle, data + "/" + RDB_ASIDE, data + "/" + RDB_CURRENT);
        }
        if (swap.exitCode() != 0) {
            throw RestoreFailure.redisNotTaken(handle, new IOException("the RDB was not renamed into place (exit "
                + swap.exitCode() + ")"));
        }
        String[] swapped = swap.stdout().split("\n", -1);
        String state = swapped[0].trim();
        String autosave = swapped.length > 1 ? swapped[1].trim() : "";

        // 3. Down without a save, judged by the container stopping: redis-cli's own answer to SHUTDOWN is unreliable.
        try {
            docker.exec(handle,
                List.of("redis-cli", "-p", port, "--no-auth-warning", "SHUTDOWN", "NOSAVE"), auth);
        } catch (IOException gone) {
            // The server took its container down before the exec answered.
        }
        try {
            waitForStopped(handle, 10_000);
        } catch (IOException running) {
            this.putBack(handle, port, data, state, autosave, auth, running);
            throw RestoreFailure.redisNotTaken(handle, new IOException("SHUTDOWN NOSAVE left the server running"));
        }

        // 4. Up on the backup.
        try {
            docker.startContainer(handle);
            awaitReady(docker, handle, Engine.REDIS, user, password, database, 60_000);
        } catch (IOException | RuntimeException failed) {
            throw "aside".equals(state)
                ? RestoreFailure.redisKeptAside(handle, data + "/" + RDB_ASIDE, data + "/" + RDB_CURRENT, failed)
                : RestoreFailure.redisNotStarted(handle, failed);
        }

        // 5. The data it had goes once it serves the backup.
        if ("aside".equals(state)) {
            try {
                DockerClient.ExecResult dropped = docker.exec(handle, List.of("rm", "-f", data + "/" + RDB_ASIDE),
                    List.of());
                if (dropped.exitCode() != 0) {
                    Blast.log("DB: redis", handle, "serves the restored RDB but kept", RDB_ASIDE, "-",
                        dropped.exitCode());
                }
            } catch (IOException kept) {
                Blast.log("DB: redis", handle, "serves the restored RDB but kept", RDB_ASIDE);
            }
        }
    }

    /** Removes a backup's {@link #RDB_INCOMING} a failed restore left; one that cannot be removed is logged. */
    private void removeIncoming(String handle, String data) {
        try {
            DockerClient.ExecResult removed = docker.exec(handle, List.of("rm", "-f", data + "/" + RDB_INCOMING),
                List.of());
            if (removed.exitCode() != 0) {
                Blast.log("DB: redis", handle, "kept", RDB_INCOMING, "after restore, exit", removed.exitCode());
            }
        } catch (IOException | RuntimeException kept) {
            Blast.log("DB: redis", handle, "kept", RDB_INCOMING, "of a failed restore");
        }
    }

    /** Puts a running Redis's data and autosave back after a restore that did not stop it; a failure is suppressed. */
    private void putBack(String handle, String port, String data, String state, String autosave, List<String> auth,
                         IOException failure) {
        try {
            DockerClient.ExecResult back = docker.exec(handle, List.of("sh", "-c", REDIS_PUT_BACK_SCRIPT,
                "hohenheim-restore-put-back", port, data, state, autosave), auth);
            if (back.exitCode() != 0) {
                failure.addSuppressed(new IOException("its data was not put back, exit " + back.exitCode()));
            }
        } catch (IOException | RuntimeException notBack) {
            failure.addSuppressed(notBack);
        }
    }

    /** Reject restore-by-restart when the data dir is a tmpfs mount (wiped on restart). */
    private void requirePersistentData(String handle, String dataPath) throws IOException {
        Object mounts = docker.inspectContainer(handle).get("Mounts");
        if (mounts instanceof List<?> list) {
            for (Object mount : list) {
                if (mount instanceof Map<?, ?> m && dataPath.equals(m.get("Destination"))) {
                    if ("tmpfs".equals(m.get("Type"))) {
                        throw ephemeralRestore(Engine.REDIS);
                    }
                    return;
                }
            }
        }
        throw new UnsupportedOperationException(
            "redis restore needs a persistent data volume; none is mounted at " + dataPath);
    }

    /** The refusal of a restore-by-restart ({@link Engine#restoresByRestart}) into an ephemeral data directory. */
    static @NonNull UnsupportedOperationException ephemeralRestore(@NonNull Engine engine) {
        return new UnsupportedOperationException(engine.token + " restore needs a persistent data volume; an"
            + " ephemeral (tmpfs) data dir is wiped by the required restart");
    }

    private void waitForStopped(String handle, long timeoutMillis) throws IOException {
        long deadline = Now.millis() + timeoutMillis;
        while (Now.millis() < deadline) {
            Object state = docker.inspectContainer(handle).get("State");
            if (state instanceof Map<?, ?> s && !Boolean.TRUE.equals(s.get("Running"))) {
                return;
            }
            try {
                Pace.sleep(Duration.ofMillis(200));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for '" + handle + "' to stop");
            }
        }
        throw new IOException("Timed out waiting for '" + handle + "' to stop for restore");
    }

    /** The bound on one readiness probe: an engine client that cannot answer in this long is "not ready yet". */
    private static final long READY_PROBE_TIMEOUT_MS = 15_000;

    /**
     * One look at an engine, never a wait: whether it answers its readiness probe now. A container that ended serves
     * nobody.
     *
     * @throws IOException when a container that is not known to have ended took no probe
     */
    static InstanceKindHandler.@NonNull Serving serving(DockerClient docker, String handle, Engine engine, String user,
                                                        String password, String database) throws IOException {
        try {
            return saysReady(engine, docker.exec(handle, engine.readyCommand(user, password, database),
                engine.readyEnv(password), READY_PROBE_TIMEOUT_MS)) ? InstanceKindHandler.Serving.SERVES
                : InstanceKindHandler.Serving.AWAY;
        } catch (IOException unasked) {
            if (exitOf(docker, handle) != null) {
                return InstanceKindHandler.Serving.AWAY;
            }
            throw unasked;
        }
    }

    /** @return whether what a readiness probe answered says its engine serves */
    private static boolean saysReady(Engine engine, DockerClient.ExecResult probe) {
        String anchor = engine.readyStdoutContains();
        return probe.exitCode() == 0 && (anchor == null || probe.stdout().contains(anchor));
    }

    /** How many of its last log lines a container that exited during the wait is failed with. */
    private static final int EXIT_LINES = 5;

    /**
     * Block until the ENGINE reports it can serve queries, probing inside the container.
     *
     * AIDEV-NOTE: a docker-published port accepts connections via docker-proxy the instant
     * the container starts, well before the engine can serve anything -- so the probe runs
     * the engine's own client over TCP inside the container, and (where the engine's client
     * lies with its exit code) demands a POSITIVE anchor in stdout as well. This is a
     * PRODUCT-tier gate on purpose: the instance contract answers "is the workload
     * running", never "can this engine serve queries" -- the same split that keeps the site
     * tier's HTTP health probe in SiteReleases rather than in InstanceService. Each probe is
     * bounded by what is left of the wait (at most READY_PROBE_TIMEOUT_MS): a probe wedged in
     * a starting engine once held a mongo create for the whole of a test run. A probe that finds the engine not ready
     * asks whether its container still runs: one that exited ends the wait AT ONCE with its exit code and last log
     * lines (an image that cannot run on the host's CPU dies in its first second, and waiting out the deadline on it
     * reported only the daemon's 409 to every exec).
     *
     * @throws IOException naming the engine when it never became ready;
     *         {@link DockerClient.ContainerExitedException} when its container stopped running first
     */
    public static void awaitReady(DockerClient docker, String handle, Engine engine, String user,
                                  String password, String database, long timeoutMillis)
            throws IOException {
        long deadline = Now.millis() + timeoutMillis;
        List<String> command = engine.readyCommand(user, password, database);
        List<String> env = engine.readyEnv(password);
        String lastOutput = null;
        IOException last = null;
        while (Now.millis() < deadline) {
            try {
                long probeBound = Math.max(1, Math.min(READY_PROBE_TIMEOUT_MS, deadline - Now.millis()));
                DockerClient.ExecResult probe = docker.exec(handle, command, env, probeBound);
                lastOutput = probe.stdout();
                if (saysReady(engine, probe)) {
                    return;   // engine reports ready
                }
            } catch (IOException e) {
                last = e;   // exec can race container startup; retry until the deadline
            }
            DockerClient.ContainerExitedException exited = exitOf(docker, handle);
            if (exited != null) {
                throw exited;
            }
            try {
                Pace.sleep(Duration.ofMillis(500));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for " + engine + " readiness");
            }
        }
        throw new IOException("Timed out waiting for " + engine + " '" + database + "' to become ready"
            + (last != null ? " (" + last.getMessage() + ")" : "")
            + (lastOutput != null && !lastOutput.isBlank()
                ? " [last probe output: " + lastOutput.trim() + "]" : ""));
    }

    /** @return the container's exit, null while it runs or when the daemon could not be asked (the wait goes on) */
    private static DockerClient.@Nullable ContainerExitedException exitOf(DockerClient docker, String handle) {
        try {
            return docker.exitOf(handle, EXIT_LINES);
        } catch (IOException unasked) {
            return null;
        }
    }
}
