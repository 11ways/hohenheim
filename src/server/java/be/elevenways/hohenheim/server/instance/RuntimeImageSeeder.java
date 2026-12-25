package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.application.SourceMarks;
import be.elevenways.hohenheim.server.docker.DockerReclaim;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.orm.seed.SeedContext;
import be.elevenways.zenit.server.orm.seed.Seeder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The built-in runtime images ("yolks"), re-asserted on every boot.
 *
 * AIDEV-NOTE: {@code sync}, not {@code ensure} or {@code once}: these rows are CODE-OWNED,
 * so an operator edit to a built-in reverts at the next boot and a deleted one comes back.
 * That is deliberate -- the image's build context lives in this repository under
 * {@code images/}, so a row that disagreed with the Dockerfile beside it would describe an
 * image nobody can build. An operator who wants a variant copies the row.
 *
 * AIDEV-NOTE: the image references are LOCAL tags, never registry paths (by
 * design): each host builds them from {@code build_context} at first
 * use. {@code incus_image} is a LOCAL alias for the same reason -- the deploy imports
 * the built Docker image into the host's Incus store rather than publishing a second image
 * ({@code RuntimeImages}), so both runtimes carry the same package list. The column stays
 * nullable because an operator-authored row may legitimately have no Incus variant, and the
 * picker reads that null as "cannot run on an Incus host".
 *
 * AIDEV-NOTE: a built-in is re-asserted under the row that IS it, the built-in row of its
 * name, never under an id this class picks ({@link #builtin}). Built-ins and a server's own
 * images share one id sequence, so an id picked here for a built-in added later is one some
 * server's own image already holds, and a sync under it would rewrite that image and switch
 * every app on it (Feeny, 2026-12-04: its own images held 9 to 13 when node-18 arrived).
 *
 * AIDEV-NOTE: a boot over built-ins already as declared writes nothing: one read of the rows their names hold, then a
 * sync only for a built-in that is missing or differs ({@link #holds}). Every server restart used to rewrite all of
 * them (a transaction, an update and a change record each), and the model is shared with linked servers.
 *
 * @author  Jelle De Loecker
 * @since  0.1.0
 */
public final class RuntimeImageSeeder implements Seeder {

    /**
     * One built-in runtime image as this code declares it.
     *
     * AIDEV-NOTE: the memory and time its build needs are facts of the IMAGE's build, never of the app on it: the
     * build runs once per server and recipe (RuntimeImageBuilds), while an app's release only lays its file over it.
     * On Gobelijn (2026-12-16) java-25-media built in 8.4 and 12.1 minutes and was killed at the 900 s default while
     * its package downloads were still running; 1800 s is what that server was raised to by hand.
     *
     * @param buildMemoryMb       the memory its build needs at least, above the build settings' own; null when those
     *                            suffice
     * @param buildTimeoutSeconds the wall clock its build needs at least, above the build settings' own; null when
     *                            those suffice
     * @param nodeHeap            how its Node.js is told the memory its container may use; null when its programs read
     *                            that themselves, or it runs no Node.js
     */
    record Builtin(@NonNull String name, @NonNull String description, @NonNull String icon,
                   @NonNull String dockerImage, @NonNull String buildContext, @Nullable String defaultCommand,
                   @Nullable Integer defaultPort, @Nullable String defaultBuildCommand,
                   @Nullable Integer buildMemoryMb, @Nullable Integer buildTimeoutSeconds,
                   @Nullable NodeHeap nodeHeap) {

        /** A built-in whose build the build settings' wall clock suffices for. */
        Builtin(@NonNull String name, @NonNull String description, @NonNull String icon,
                @NonNull String dockerImage, @NonNull String buildContext, @Nullable String defaultCommand,
                @Nullable Integer defaultPort, @Nullable String defaultBuildCommand, @Nullable Integer buildMemoryMb) {
            this(name, description, icon, dockerImage, buildContext, defaultCommand, defaultPort, defaultBuildCommand,
                buildMemoryMb, null, null);
        }

        /** This built-in, which runs a Node.js told its memory so. */
        @NonNull Builtin onNode(@NonNull NodeHeap heap) {
            return new Builtin(this.name, this.description, this.icon, this.dockerImage, this.buildContext,
                this.defaultCommand, this.defaultPort, this.defaultBuildCommand, this.buildMemoryMb,
                this.buildTimeoutSeconds, heap);
        }
    }

    /** The wall clock the builds of the large built-ins need: an apt layer of several hundred MB and a browser. */
    private static final int LARGE_BUILD_SECONDS = 1800;

    /** Every built-in, in the order they were added: an empty database numbers them as every server has them. */
    static final List<Builtin> BUILTINS = List.of(
        new Builtin("node-22",
            "Node.js 22 on Debian, with npm, git and a login shell.",
            "code", "hohenheim/node-22:1", "images/node-22",
            "npm start", 3000, "npm ci && npm run build --if-present", null).onNode(NodeHeap.BY_ITS_LIMIT),

        new Builtin("java-21",
            "Temurin JDK 21 with Gradle and Maven homes inside the data directory.",
            "flask", "hohenheim/java-21:1", "images/java-21",
            "java -jar app.jar", 8080, "./gradlew --no-daemon build", null),

        new Builtin("debian-13",
            "A plain Debian userland for a workspace that installs its own tools.",
            "terminal", "hohenheim/debian-13:1", "images/debian-13",
            null, null, null, null),

        new Builtin("static",
            "Serves the files in the data directory over HTTP; nothing to install.",
            "file-lines", "hohenheim/static:1", "images/static",
            null, 8080, null, null),

        // AIDEV-NOTE: node-16, node-12 and node-10 exist for the Phoenix migration's Alchemy
        // apps, which run on EOL Node (16.13.2, 12.18.2/12.16.2 and 10.15.3 in production).
        // The base tags are the last releases of those lines, so the runtime is newer than
        // the app was pinned to but the major -- the only thing Alchemy's native modules care
        // about -- matches. All three Dockerfiles carry the archive.debian.org rewrite their EOL Debian needs. Tag :2
        // of these three adds the exiv2 command (as :3 of node-18 and up); tag :3 of node-16 is the first with that
        // rewrite, as :2 could no longer be built once bullseye's security packages were archived.
        new Builtin("node-16",
            "Node.js 16 on Debian, for a legacy app that cannot run on a current release.",
            "code", "hohenheim/node-16:3", "images/node-16",
            "npm start", 3000, "npm ci && npm run build --if-present", null).onNode(NodeHeap.BY_THE_MACHINE),

        new Builtin("node-12",
            "Node.js 12 on Debian buster, for a legacy app that cannot run on a current release.",
            "code", "hohenheim/node-12:2", "images/node-12",
            "npm start", 3000, "npm ci && npm run build --if-present", null).onNode(NodeHeap.BY_THE_MACHINE),

        new Builtin("node-10",
            "Node.js 10 on Debian buster, the oldest runtime still offered.",
            "code", "hohenheim/node-10:2", "images/node-10",
            "npm start", 3000, "npm ci && npm run build --if-present", null).onNode(NodeHeap.BY_THE_MACHINE),

        // AIDEV-NOTE: java-25 exists because the Zenit chain targets Java 25 (its apps
        // declare sourceCompatibility VERSION_25), so a Zenit application cannot run on
        // java-21 at all. java-21 stays for workloads pinned to it.
        new Builtin("java-25",
            "Temurin JDK 25 with Gradle and Maven homes inside the data directory.",
            "flask", "hohenheim/java-25:1", "images/java-25",
            "java -jar app.jar", 8080, "./gradlew --no-daemon build", null),

        // AIDEV-NOTE: node-18, node-20 and node-24 exist for the Merlina migration's Alchemy
        // sites (18.12, 20.8 to 20.19 and 24.13 in production), whose node_modules are copied
        // and never reinstalled: their Dockerfiles carry the image, exiv2, X and GL libraries
        // those modules shell out to or link. node-24-chrome adds a Chrome and Ghostscript
        // for an app that prints its own PDFs (the old Arcana).
        // AIDEV-NOTE: tag :2 moved these images to Ubuntu 22.04, the system those modules were
        // compiled on (a canvas built there links libjpeg.so.8, which Debian does not ship); tag :3
        // adds the exiv2 command alchemy-media runs on every upload. A host never rebuilds a tag it
        // holds, so a changed Dockerfile is a new tag: an app takes the new image at its next deploy. Only on a
        // Docker server: the Incus alias (incusAlias) carries no tag, so an Incus server keeps the image it imported.
        new Builtin("node-18",
            "Node.js 18 on Ubuntu 22.04, with the image and graphics libraries a copied legacy site links.",
            "code", "hohenheim/node-18:3", "images/node-18",
            "npm start", 3000, "npm ci && npm run build --if-present", null).onNode(NodeHeap.BY_THE_MACHINE),

        new Builtin("node-20",
            "Node.js 20 on Ubuntu 22.04, with the image and graphics libraries a copied legacy site links.",
            "code", "hohenheim/node-20:3", "images/node-20",
            "npm start", 3000, "npm ci && npm run build --if-present", null).onNode(NodeHeap.BY_ITS_LIMIT),

        new Builtin("node-24",
            "Node.js 24 on Ubuntu 22.04, with the image and graphics libraries a copied legacy site links.",
            "code", "hohenheim/node-24:3", "images/node-24",
            "npm start", 3000, "npm ci && npm run build --if-present", null).onNode(NodeHeap.BY_ITS_LIMIT),

        // AIDEV-NOTE: 4096 MiB, because the build was killed for memory at 2.05 GB under the default 2048 (live,
        // 2026-12-04) and built under 6144. Kaniko's --reproducible rewrite (DockerfileBuilder) holds the image's
        // layers at its end, and this image's are the apt layer of the graphics and X libraries plus Chrome for
        // Testing, unpacked by its own RUN step: well past the 2 GB the kill shows, about half of 4096. The peak was
        // never measured; a build killed under this figure says so and names it (SandboxedBuilds).
        new Builtin("node-24-chrome",
            "Node.js 24 on Ubuntu 22.04 with Chrome and Ghostscript, for an app that prints its own PDFs.",
            "code", "hohenheim/node-24-chrome:3", "images/node-24-chrome",
            "npm start", 3000, "npm ci && npm run build --if-present", 4096, LARGE_BUILD_SECONDS,
            NodeHeap.BY_ITS_LIMIT),

        // AIDEV-NOTE: kerberos-kdc is the image of the "Kerberos KDC" starter template's container app (KerberosKdc),
        // a built-in so every server builds it from its packaged context as a workspace's runtime is built
        // (DockerContainerKind builds a container app's image when it names a built-in's). A workspace may run on it
        // too: it is a Debian userland with MIT Kerberos. Its tag is a hash of its context, so an edit of the image is a
        // new tag every server builds; the starter's seeder moves its template and apps onto it.
        new Builtin(KerberosKdc.RUNTIME_IMAGE,
            "MIT Kerberos (krb5kdc and kadmind) on Debian, the image of the Kerberos KDC app.",
            "key", KerberosKdc.reference(), KerberosKdc.BUILD_CONTEXT,
            null, null, null, null),

        // AIDEV-NOTE: java-25-browsing is java-25 plus Sketerm's headless browser, the program zenit-browsing runs to
        // print PDFs and drive web pages (a Zenit app finds it as `sketerm` on the PATH). Its own image for the reason
        // node-24-chrome is one: the browser is several hundred MB. 4096 MiB follows node-24-chrome, whose layers are
        // the same kind and size (a library apt layer plus an unpacked browser); this build's peak was never measured.
        // Tag :2 takes Sketerm 0.2.6, whose browser keeps its shared memory out of /dev/shm.
        new Builtin("java-25-browsing",
            "Temurin JDK 25 with Sketerm's headless browser, for a Zenit app that prints PDFs or drives web pages.",
            "flask", "hohenheim/java-25-browsing:2", "images/java-25-browsing",
            "java -jar app.jar", 8080, "./gradlew --no-daemon build", 4096, LARGE_BUILD_SECONDS, null),

        // AIDEV-NOTE: java-25-media is java-25-browsing plus ffmpeg, fpcalc and Python with venv, for a Zenit app that
        // reads, fingerprints and converts audio (Ampcove, RULINGS 2026-12-16 01:20). Its own image for the reason
        // java-25-browsing is one: ffmpeg's libraries are several hundred MB more (1.42 GB in all, measured on aeor).
        // 4096 MiB follows java-25-browsing, whose layers it holds plus one apt layer more; its peak was not measured.
        new Builtin("java-25-media",
            "Temurin JDK 25 with Sketerm's headless browser, ffmpeg, fpcalc and Python, for a Zenit app that works"
                + " with audio and video.",
            "flask", "hohenheim/java-25-media:2", "images/java-25-media",
            "java -jar app.jar", 8080, "./gradlew --no-daemon build", 4096, LARGE_BUILD_SECONDS, null));

    public RuntimeImageSeeder() {
    }

    @Override
    public void seed(@NonNull SeedContext ctx) {

        RuntimeImageModel images = Models.get(RuntimeImageModel.class);
        Map<String, Row> held = new HashMap<>();
        List<String> names = BUILTINS.stream().map(Builtin::name).toList();
        for (Row row : images.find().withTrashed().noCache().where(RuntimeImageModel.NAME.in(names))
                .orderBy(RuntimeImageModel.ID, SortOrder.ASC).all()) {
            held.putIfAbsent(row.get(RuntimeImageModel.NAME), row);
        }

        for (Builtin declared : BUILTINS) {
            builtin(ctx, images, held.get(declared.name()), declared);
        }
    }

    /**
     * @return the memory the build of a built-in runtime image needs at least, as this code declares it; null for an
     *         image of the server's own, and for a built-in whose build the build settings suffice for
     */
    public static @Nullable Integer buildMemoryMbOf(@NonNull Row image) {
        Builtin declared = declaredOf(image);
        return declared == null ? null : declared.buildMemoryMb();
    }

    /**
     * @return the wall clock the build of a built-in runtime image needs at least, as this code declares it; null for
     *         an image of the server's own, and for a built-in whose build the build settings suffice for
     */
    public static @Nullable Integer buildTimeoutSecondsOf(@NonNull Row image) {
        Builtin declared = declaredOf(image);
        return declared == null ? null : declared.buildTimeoutSeconds();
    }

    /**
     * @return how the Node.js of a runtime image is told its memory, as the built-in whose recipe it is built from
     *         declares it; null for a recipe that runs none, or an image without one of these recipes
     */
    public static @Nullable NodeHeap nodeHeapOf(@NonNull Row image) {
        for (Builtin declared : BUILTINS) {
            if (declared.buildContext().equals(image.get(RuntimeImageModel.BUILD_CONTEXT))) {
                return declared.nodeHeap();
            }
        }
        return null;
    }

    /** @return the built-in an image reference names, in any version of it; null for any other image */
    static @Nullable Builtin named(@NonNull String reference) {
        String repository = DockerReclaim.repositoryOf(reference.trim());
        for (Builtin declared : BUILTINS) {
            if (DockerReclaim.repositoryOf(declared.dockerImage()).equals(repository)) {
                return declared;
            }
        }
        return null;
    }

    /** @return the built-in this code declares under the image's name, null for an image of the server's own */
    private static @Nullable Builtin declaredOf(@NonNull Row image) {
        if (!Boolean.TRUE.equals(image.get(RuntimeImageModel.BUILTIN))) {
            return null;
        }
        for (Builtin declared : BUILTINS) {
            if (declared.name().equals(image.get(RuntimeImageModel.NAME))) {
                return declared;
            }
        }
        return null;
    }

    /**
     * Re-asserts one built-in under the built-in row of its name, or a new row when the server has none yet; a row
     * already as declared is left alone.
     *
     * AIDEV-NOTE: a built-in's name is code-owned (an edit reverts here, the panel refuses one), so the built-in row of
     * a name is that built-in on every server, whatever id it got there. An image of the server's own that holds the
     * name keeps it and its apps: the built-in is then not offered on that server, and the log says so.
     *
     * @param held the first row by id holding the built-in's name, trashed or not; null when none does
     */
    private static void builtin(SeedContext ctx, RuntimeImageModel images, @Nullable Row held, Builtin declared) {
        String name = declared.name();
        if (held != null && !Boolean.TRUE.equals(held.get(RuntimeImageModel.BUILTIN))) {
            Blast.log("RUNTIME IMAGE: the built-in", name, "is not offered here: an image of this server's own"
                + " holds its name");
            return;
        }
        Map<Field<?, ?>, Object> columns = columns(declared);
        if (held != null && holds(held, columns)) {
            return;
        }
        Integer id = held == null ? null : held.get(RuntimeImageModel.ID);
        if (id == null) {
            Row newest = images.find().withTrashed().noCache().orderBy(RuntimeImageModel.ID, SortOrder.DESC).first();
            Integer last = newest == null ? null : newest.get(RuntimeImageModel.ID);
            id = last == null ? 1 : last + 1;
        } else {
            // What the releases of the apps on it were made with, while its row still says it: their backups go on.
            SourceMarks.recordBeforeMove(held);
        }
        ctx.sync(images, id, row -> columns.forEach((field, value) -> row.set(field.getName(), value)));
    }

    /** @return whether the stored row already holds every column as declared */
    private static boolean holds(@NonNull Row stored, @NonNull Map<Field<?, ?>, Object> columns) {
        for (Map.Entry<Field<?, ?>, Object> column : columns.entrySet()) {
            if (!Objects.equals(column.getKey().getValue(stored), column.getValue())) {
                return false;
            }
        }
        return true;
    }

    /** The Incus image store alias a converted runtime image is imported under. */
    static String incusAlias(String name) {
        return "hohenheim/" + name;
    }

    /** @return every column a built-in's row holds, as this code declares it, in a map that keeps a null value */
    private static @NonNull Map<Field<?, ?>, Object> columns(@NonNull Builtin declared) {
        Map<Field<?, ?>, Object> columns = new LinkedHashMap<>();
        columns.put(RuntimeImageModel.NAME, declared.name());
        columns.put(RuntimeImageModel.DESCRIPTION, declared.description());
        columns.put(RuntimeImageModel.ICON, declared.icon());
        columns.put(RuntimeImageModel.DOCKER_IMAGE, declared.dockerImage());
        columns.put(RuntimeImageModel.INCUS_IMAGE, incusAlias(declared.name()));
        columns.put(RuntimeImageModel.BUILD_CONTEXT, declared.buildContext());
        columns.put(RuntimeImageModel.DEFAULT_COMMAND, declared.defaultCommand());
        columns.put(RuntimeImageModel.DEFAULT_PORT, declared.defaultPort());
        columns.put(RuntimeImageModel.DEFAULT_BUILD_COMMAND, declared.defaultBuildCommand());
        columns.put(RuntimeImageModel.WORKDIR, "/home/site");
        columns.put(RuntimeImageModel.SHELL, "/bin/bash");
        columns.put(RuntimeImageModel.UID_MODE, RuntimeImageModel.UID_MAPPED);
        columns.put(RuntimeImageModel.BUILTIN, true);
        columns.put(RuntimeImageModel.ENABLED, true);
        return columns;
    }
}
