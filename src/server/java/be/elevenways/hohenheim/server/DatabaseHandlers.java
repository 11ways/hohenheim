package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.domino.common.DominoFile;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.server.cms.DatabaseDumpParts;
import be.elevenways.hohenheim.server.cms.HohenheimFlash;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.util.Closeables;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.DurableFiles;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Managed databases: dump download + restore upload.
 */
final class DatabaseHandlers {

    private static void downloadFailure(@NonNull Conduit conduit, boolean busy) {
        conduit.setResponseStatus(busy ? 409 : 503);
        conduit.endWithContentType("text/plain; charset=utf-8",
            HohenheimMicrocopy.DATABASE_TAB.of(busy ? "download_busy" : "download_failed")
                .resolve(conduit.getLocales(), conduit.getMessageResolver()));
    }

    private DatabaseHandlers() {
    }

    static void init() {
        DatabaseService databaseService = new DatabaseService();

        HohenheimEndpoints.DATABASES_BACKUP.setHandler(conduit -> {
            // AIDEV-NOTE: this is a side-effecting GET (it execs a full dump and records an
            // activity row). The route stays GET because it is a file DOWNLOAD -- the CMS
            // row-action download mechanism is a link and CmsActionResult cannot stream, so
            // a POST twin of the RESTORE endpoint is not reachable without a chain change.
            // Instead a Fetch-Metadata check refuses a CROSS-SITE drive: an <img src>/auto-
            // navigation from an attacker page rides the victim's session cookie and would
            // otherwise force a production dump + a false audit row attributing it to them.
            // A same-origin link click (same-origin/same-site) and a top-level navigation
            // (none) are allowed; a header-less non-browser client is not the CSRF victim.
            if (HandlerSupport.isCrossSiteBrowserRequest(conduit)) {
                conduit.notFound();
                return null;
            }
            String name = conduit.getParameter(HohenheimEndpoints.DATABASE_NAME);
            DatabaseService.BackupStream dump;
            try {
                // STREAMED: the dump is never held in the heap (a large database used to be
                // a controller OOM reachable by any backups holder), and its size is a long.
                dump = databaseService.backupStream(name);
            } catch (DomainRefusal refused) {
                downloadFailure(conduit, refused.is(HohenheimRefusalReason.DATABASE_BUSY));
                return null;
            } catch (Violations refused) {
                // AIDEV-NOTE: absence and refusal are ONE answer here. The URL is keyed by
                // NAME, so distinguishing them would turn this endpoint into an oracle
                // over every other tenant's database names -- exactly what the /manage
                // list scope refuses to leak. 404, never 403, never a redirect that says
                // which panel the caller does not belong to.
                conduit.notFound();
                return null;
            } catch (IOException e) {
                // A real failure for a caller who PASSED the gate (daemon down, no engine instance yet): the server
                // log names its cause, the caller reads the safe words.
                Blast.log("DB: backup of", name, "failed -", ConsoleRedaction.withoutUrlCredentials(e.getMessage()));
                downloadFailure(conduit, false);
                return null;
            }
            try {
                recordOn(name, Change.fact(HohenheimActivityAction.BACKUP_DOWNLOADED));
            } catch (RuntimeException | Error failed) {
                // Nothing will serve the stream now; its unlinked file is freed on close.
                // The record failure is the one worth reporting.
                Closeables.closeQuietly(dump);
                throw failed;
            }
            return HandlerSupport.downloadStream(dump.contentType(), dump.filename(),
                dump.content(), dump.size());
        });

        HohenheimEndpoints.DATABASES_RESTORE.setHandler(conduit -> {
            String name = conduit.getParameter(HohenheimEndpoints.DATABASE_NAME);
            RouteTarget restorePage = restorePageTarget(name);
            if (!(conduit.getFormData().get("dump") instanceof DominoFile file) || file.getSize() == 0) {
                HohenheimFlash.error(conduit, HohenheimMicrocopy.DATABASE_TAB.of("dump_required")
                    .withArg("name", name));
                return HandlerSupport.redirect(restorePage);
            }
            Row database = Models.get(DatabaseModel.class).findByName(name);
            if (database == null) {
                HohenheimFlash.error(conduit, HohenheimMicrocopy.DATABASE_TAB.of("restore_failed")
                    .withArg("name", name));
                return HandlerSupport.redirect(restorePage);
            }
            // AIDEV-NOTE: the upload is THE outside dump restore (DatabaseDumpParts.RESTORE_FILE), the tool's own: the
            // file is staged owner-only, then the operation admits the call and runs it in the background, a fresh
            // dump of the database first. Its availability refuses at once (database_busy, no backup target, not
            // serving) and nothing runs; once a run started it owns the staged file and its directory.
            // AIDEV-TODO: the multipart lane already holds the file in heap (zenit parses the whole body, and
            // DominoFile offers only getBytes); streaming it to disk needs the raw-body lane (use:CmsUpload.to), which
            // does not yet wait for the form's CmsConfirm hold, so the destructive confirmation would be skipped. A
            // large dump comes in through an app's or a site's files instead (SFTP), by tool.
            Path staging = null;
            Long run = null;
            try {
                staging = DatabaseBackups.stagingDirectory("upload-");
                // Created owner-only and empty before a byte of the dump is written into it.
                Path upload = Files.createFile(staging.resolve("upload"));
                DurableFiles.restrictToOwner(upload);
                Files.write(upload, file.getBytes());
                run = OperationPipeline.invoke(OperationRequest.of(
                        DatabaseDumpParts.RESTORE_FILE, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(AccessContext.of(conduit))
                    .subjects(List.of(database))
                    .preset(DatabaseDumpParts.FileInput.STAGED)
                    .attachment(DatabaseDumpParts.STAGED_DUMP, upload)).run();
            } catch (DomainRefusal refused) {
                Blast.log("DB: restore of", name, "refused -", refused.getMessage());
                HohenheimFlash.error(conduit, refused.shown());
                return HandlerSupport.redirect(restorePage);
            } catch (Violations refused) {
                Blast.log("DB: restore of", name, "refused -", refused.getMessage());
                HohenheimFlash.error(conduit, HandlerSupport.violationMessage(refused));
                return HandlerSupport.redirect(restorePage);
            } catch (IOException | UncheckedIOException e) {
                Blast.log("DB: restore of", name, "failed -", e.getMessage());
                HohenheimFlash.error(conduit, HohenheimMicrocopy.DATABASE_TAB.of("restore_failed")
                    .withArg("name", name));
                return HandlerSupport.redirect(restorePage);
            } finally {
                // Until a run owns it, the plaintext dump is this request's to remove, whatever ended it.
                if (run == null) {
                    FileTrees.deleteQuietly(staging);
                }
            }
            return HandlerSupport.redirect(CmsRoutes.operationRun(HohenheimSlugs.ADMIN, HohenheimSlugs.DATABASES,
                Objects.requireNonNull(run, "the restore runs in the background")));
        });
    }

    /**
     * Records an event on the named database's own record (these rows used to be filed under the name, which no
     * record id ever matched); a name no record holds records nothing.
     */
    private static void recordOn(@NonNull String name, @NonNull Change change) {
        Row database = Models.get(DatabaseModel.class).findByName(name);
        if (database != null) {
            History.event(Models.get(DatabaseModel.class), database.get(DatabaseModel.ID), change);
        }
    }

    /** The CMS restore tab for a named database (falls back to the list when unknown). */
    private static @NonNull RouteTarget restorePageTarget(String name) {
        Row row = Models.get(DatabaseModel.class).find().where(DatabaseModel.NAME.eq(name)).first();
        if (row == null) {
            return CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.DATABASES);
        }
        return CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DATABASES, row.get(DatabaseModel.ID),
            HohenheimSlugs.Tab.RESTORE);
    }
}
