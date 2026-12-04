package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.orm.seed.SeedContext;
import be.elevenways.zenit.server.orm.seed.Seeder;
import org.checkerframework.checker.nullness.qual.NonNull;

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
 * @author  Jelle De Loecker
 * @since  0.1.0
 */
public final class RuntimeImageSeeder implements Seeder {

    public RuntimeImageSeeder() {
    }

    @Override
    public void seed(@NonNull SeedContext ctx) {

        RuntimeImageModel images = Models.get(RuntimeImageModel.class);

        // In the order they were added: an empty database numbers them as every server has them.
        builtin(ctx, images, "node-22",
            "Node.js 22 on Debian, with npm, git and a login shell.",
            "code", "hohenheim/node-22:1", "images/node-22",
            "npm start", 3000, "npm ci && npm run build --if-present");

        builtin(ctx, images, "java-21",
            "Temurin JDK 21 with Gradle and Maven homes inside the data directory.",
            "flask", "hohenheim/java-21:1", "images/java-21",
            "java -jar app.jar", 8080, "./gradlew --no-daemon build");

        builtin(ctx, images, "debian-13",
            "A plain Debian userland for a workspace that installs its own tools.",
            "terminal", "hohenheim/debian-13:1", "images/debian-13",
            null, null, null);

        builtin(ctx, images, "static",
            "Serves the files in the data directory over HTTP; nothing to install.",
            "file-lines", "hohenheim/static:1", "images/static",
            null, 8080, null);

        // AIDEV-NOTE: node-16, node-12 and node-10 exist for the Phoenix migration's Alchemy
        // apps, which run on EOL Node (16.13.2, 12.18.2/12.16.2 and 10.15.3 in production).
        // The base tags are the last releases of those lines, so the runtime is newer than
        // the app was pinned to but the major -- the only thing Alchemy's native modules care
        // about -- matches. node-12's and node-10's Dockerfiles carry the archive.debian.org
        // rewrite buster needs.
        builtin(ctx, images, "node-16",
            "Node.js 16 on Debian, for a legacy app that cannot run on a current release.",
            "code", "hohenheim/node-16:1", "images/node-16",
            "npm start", 3000, "npm ci && npm run build --if-present");

        builtin(ctx, images, "node-12",
            "Node.js 12 on Debian buster, for a legacy app that cannot run on a current release.",
            "code", "hohenheim/node-12:1", "images/node-12",
            "npm start", 3000, "npm ci && npm run build --if-present");

        builtin(ctx, images, "node-10",
            "Node.js 10 on Debian buster, the oldest runtime still offered.",
            "code", "hohenheim/node-10:1", "images/node-10",
            "npm start", 3000, "npm ci && npm run build --if-present");

        // AIDEV-NOTE: java-25 exists because the Zenit chain targets Java 25 (its apps
        // declare sourceCompatibility VERSION_25), so a Zenit application cannot run on
        // java-21 at all. java-21 stays for workloads pinned to it.
        builtin(ctx, images, "java-25",
            "Temurin JDK 25 with Gradle and Maven homes inside the data directory.",
            "flask", "hohenheim/java-25:1", "images/java-25",
            "java -jar app.jar", 8080, "./gradlew --no-daemon build");

        // AIDEV-NOTE: node-18, node-20 and node-24 exist for the Merlina migration's Alchemy
        // sites (18.12, 20.8 to 20.19 and 24.13 in production), whose node_modules are copied
        // and never reinstalled: their Dockerfiles carry the image, exiv2, X and GL libraries
        // those modules shell out to or link. node-24-chrome adds a Chrome and Ghostscript
        // for an app that prints its own PDFs (the old Arcana).
        // AIDEV-NOTE: tag :2 is these images on Ubuntu 22.04, the system those modules were
        // compiled on (a canvas built there links libjpeg.so.8, which Debian does not ship). A
        // host never rebuilds a tag it holds, so a changed Dockerfile is a new tag: an app
        // takes the new image at its next deploy.
        builtin(ctx, images, "node-18",
            "Node.js 18 on Ubuntu 22.04, with the image and graphics libraries a copied legacy site links.",
            "code", "hohenheim/node-18:2", "images/node-18",
            "npm start", 3000, "npm ci && npm run build --if-present");

        builtin(ctx, images, "node-20",
            "Node.js 20 on Ubuntu 22.04, with the image and graphics libraries a copied legacy site links.",
            "code", "hohenheim/node-20:2", "images/node-20",
            "npm start", 3000, "npm ci && npm run build --if-present");

        builtin(ctx, images, "node-24",
            "Node.js 24 on Ubuntu 22.04, with the image and graphics libraries a copied legacy site links.",
            "code", "hohenheim/node-24:2", "images/node-24",
            "npm start", 3000, "npm ci && npm run build --if-present");

        builtin(ctx, images, "node-24-chrome",
            "Node.js 24 on Ubuntu 22.04 with Chrome and Ghostscript, for an app that prints its own PDFs.",
            "code", "hohenheim/node-24-chrome:2", "images/node-24-chrome",
            "npm start", 3000, "npm ci && npm run build --if-present");
    }

    /**
     * Re-asserts one built-in under the built-in row of its name, or a new row when the server has none yet.
     *
     * AIDEV-NOTE: a built-in's name is code-owned (an edit reverts here, the panel refuses one), so the built-in row of
     * a name is that built-in on every server, whatever id it got there. An image of the server's own that holds the
     * name keeps it and its apps: the built-in is then not offered on that server, and the log says so.
     */
    private static void builtin(SeedContext ctx, RuntimeImageModel images, String name, String description,
                                String icon, String dockerImage, String buildContext, String defaultCommand,
                                Integer defaultPort, String defaultBuildCommand) {
        Row held = images.find().withTrashed().noCache().where(RuntimeImageModel.NAME.eq(name)).first();
        if (held != null && !Boolean.TRUE.equals(held.get(RuntimeImageModel.BUILTIN))) {
            Blast.log("RUNTIME IMAGE: the built-in", name, "is not offered here: an image of this server's own"
                + " holds its name");
            return;
        }
        Integer id = held == null ? null : held.get(RuntimeImageModel.ID);
        if (id == null) {
            Row newest = images.find().withTrashed().noCache().orderBy(RuntimeImageModel.ID, SortOrder.DESC).first();
            Integer last = newest == null ? null : newest.get(RuntimeImageModel.ID);
            id = last == null ? 1 : last + 1;
        }
        ctx.sync(images, id, row -> image(row, name, description, icon, dockerImage, buildContext, defaultCommand,
            defaultPort, defaultBuildCommand));
    }

    /** The Incus image store alias a converted runtime image is imported under. */
    static String incusAlias(String name) {
        return "hohenheim/" + name;
    }

    private static void image(Row row, String name, String description, String icon,
                              String dockerImage, String buildContext,
                              String defaultCommand, Integer defaultPort,
                              String defaultBuildCommand) {
        row.set(RuntimeImageModel.NAME, name);
        row.set(RuntimeImageModel.DESCRIPTION, description);
        row.set(RuntimeImageModel.ICON, icon);
        row.set(RuntimeImageModel.DOCKER_IMAGE, dockerImage);
        row.set(RuntimeImageModel.INCUS_IMAGE, incusAlias(name));
        row.set(RuntimeImageModel.BUILD_CONTEXT, buildContext);
        row.set(RuntimeImageModel.DEFAULT_COMMAND, defaultCommand);
        row.set(RuntimeImageModel.DEFAULT_PORT, defaultPort);
        row.set(RuntimeImageModel.DEFAULT_BUILD_COMMAND, defaultBuildCommand);
        row.set(RuntimeImageModel.WORKDIR, "/home/site");
        row.set(RuntimeImageModel.SHELL, "/bin/bash");
        row.set(RuntimeImageModel.UID_MODE, RuntimeImageModel.UID_MAPPED);
        row.set(RuntimeImageModel.BUILTIN, true);
        row.set(RuntimeImageModel.ENABLED, true);
    }
}
