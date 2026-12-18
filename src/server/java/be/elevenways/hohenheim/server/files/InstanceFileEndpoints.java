package be.elevenways.hohenheim.server.files;

import be.elevenways.domino.common.DominoFile;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.api.ApiConduits;
import be.elevenways.hohenheim.server.cms.HohenheimFlash;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.zenit.common.data.DataPage;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.DryResult;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.routing.ParameterDefinition;
import be.elevenways.zenit.common.routing.RequestBodyTooLargeException;
import be.elevenways.zenit.common.routing.RouteLocation;
import be.elevenways.zenit.common.routing.ReturnPath;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.http.HttpConduit;
import be.elevenways.zenit.server.http.ReturnTarget;
import be.elevenways.zenit.server.http.body.FormSubmissionRawValues;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The two file-manager transports: the Files tab's HTML lane and the {@code /api/v1}
 * automation lane. Neither makes an authorization decision -- both call
 * {@link InstanceFiles}, which asks for {@code files.read} or {@code files.write} on the
 * SERVICE. A handler that re-implemented either would be a second policy, and a second
 * policy is how an API becomes a wider door than the UI it mirrors.
 *
 * AIDEV-NOTE: the API lane resolves its instance through the same
 * "absent, trashed OR not permitted are ONE answer" 404 the rest of InstanceApi uses, so
 * probing another tenant's id is indistinguishable from probing a nonexistent one. The
 * HTML lane inherits the same property from the /manage resource scope plus the service
 * gate, whose refusal text never names the missing capability.
 */
public final class InstanceFileEndpoints {

    /** The files page's action ending one of the viewer's open SFTP sessions on the app. */
    public static final String END_SFTP_SESSION = "end_sftp_session";

    private InstanceFileEndpoints() {
    }

    public static void init() {
        initHtmlLane();
        initApiLane();
        VolumeFileOperations.init();
        InstanceFileOperations.init();
    }

    // -- HTML lane ------------------------------------------------------------

    private static void initHtmlLane() {
        htmlLane(HohenheimEndpoints.INSTANCE_FILE_DOWNLOAD, HohenheimEndpoints.INSTANCE_FILE_ACTION,
            HohenheimEndpoints.INSTANCE_ID, FileRoot::app);
        htmlLane(HohenheimEndpoints.SITE_FILE_DOWNLOAD, HohenheimEndpoints.SITE_FILE_ACTION,
            HohenheimEndpoints.SITE_ID, FileRoot::site);
        htmlLane(HohenheimEndpoints.BACKUP_FILE_DOWNLOAD, HohenheimEndpoints.BACKUP_FILE_ACTION,
            HohenheimEndpoints.BACKUP_ID, FileRoot::backup);
        // The path suggestions of a site's settings read through the same gate as its Files tab (SiteFiles).
        HohenheimEndpoints.SITE_FILE_SUGGESTIONS.setHandler(conduit -> {
            Integer siteId = conduit.getParameter(HohenheimEndpoints.SITE_ID);
            return new DryResult<>(DataPage.singlePage(siteId == null ? List.of()
                : SiteFiles.suggestions(siteId, conduit.getParameter(HohenheimEndpoints.PROVIDER_TEXT))));
        });
    }

    /** One Files tab's download and action routes, over the record its id parameter names. */
    private static void htmlLane(@NonNull Endpoint<Object> download, @NonNull Endpoint<Object> action,
                                 @NonNull ParameterDefinition<Integer> id,
                                 @NonNull IntFunction<? extends FileRoot> rootOf) {
        download.setHandler(conduit -> {
            Integer recordId = conduit.getParameter(id);
            String path = conduit.getQueryParam("path");
            if (recordId == null || path == null || path.isEmpty()) {
                conduit.notFound();
                return null;
            }
            FileRoot root = rootOf.apply(recordId);
            try {
                return FileDownloads.answer(new InstanceFiles().download(root, path));
            } catch (Violations refused) {
                return HandlerSupport.redirectUntyped(filesUrl(conduit, root, parentOf(path), refused));
            } catch (IOException unstarted) {
                return HandlerSupport.redirectUntyped(filesUrl(conduit, root, parentOf(path),
                    Violations.ofForm(FileFailure.of(unstarted).words())));
            }
        });

        action.setHandler(conduit -> {
            Integer recordId = conduit.getParameter(id);
            if (recordId == null) {
                conduit.notFound();
                return null;
            }
            FileRoot root = rootOf.apply(recordId);
            Map<String, Object> form = FormSubmissionRawValues.fromConduit(conduit);
            String verb = string(form, "action");
            String path = string(form, "path");
            String back = string(form, "directory");
            // A backup's tab posts its two presses alone: nothing of it is packed, unpacked or written.
            if (root instanceof FileRoot.Backup backup) {
                return BackupFileActions.perform(conduit, backup, verb, form, filesUrl(conduit, root, back, null));
            }
            if (ARCHIVE_VERBS.contains(verb)) {
                return startArchiveRun(conduit, root, verb, path, string(form, "target"), back);
            }
            try {
                if (END_SFTP_SESSION.equals(verb)) {
                    HohenheimSftp.end(AccessContext.of(conduit), root, string(form, "session"));
                } else {
                    perform(root, verb, form, path);
                }
            } catch (Violations refused) {
                return HandlerSupport.redirectUntyped(filesUrl(conduit, root,
                    back.isEmpty() ? parentOf(path) : back, refused));
            }
            return HandlerSupport.redirectUntyped(filesUrl(conduit, root,
                back.isEmpty() ? parentOf(path) : back, null));
        });
    }

    /** The Files tab's two background verbs: unpack the archive at path into target, pack the folder at path. */
    private static final Set<String> ARCHIVE_VERBS = Set.of("extract", "archive");

    /**
     * Starts the verb's operation in the background through the pipeline, as every placed operation is run, and
     * draws the tab again with the run named, which the record's heading then follows live; a refusal is the tab's
     * flash, as every other verb's.
     */
    private static @NonNull ActionResult<Object> startArchiveRun(@NonNull Conduit conduit, @NonNull FileRoot root,
                                                                 @NonNull String verb, @NonNull String path,
                                                                 @NonNull String target, @NonNull String back) {
        boolean extract = "extract".equals(verb);
        Operation<Row, InstanceFileOperations.MoveInput, String> operation = switch (root) {
            case FileRoot.App app -> extract ? InstanceFileOperations.EXTRACT : InstanceFileOperations.PACK;
            case FileRoot.Site site -> extract ? InstanceFileOperations.EXTRACT_SITE : InstanceFileOperations.PACK_SITE;
            // No Files tab draws a shared folder: an archive is neither packed nor unpacked there.
            case FileRoot.Folder folder -> throw new IllegalStateException("No Files tab offers shared folder "
                + folder.folderId());
            // A backup is never written: what it holds comes back through a restore (BackupFileActions).
            case FileRoot.Backup backup -> throw new IllegalStateException("A backup's Files tab packs nothing");
        };
        String directory = back.isEmpty() ? parentOf(path) : back;
        Row subject = root.model().findById(root.recordId());
        Long run;
        try {
            run = OperationPipeline.invoke(OperationRequest.of(operation, CmsPlacementSurface.ADMIN_ACTION)
                .caller(AccessContext.of(conduit))
                .subjects(subject == null ? List.of() : List.of(subject))
                .form(Map.of(InstanceFileOperations.PATH.getName(), path,
                    InstanceFileOperations.TO.getName(), target))).run();
        } catch (Violations refused) {
            return HandlerSupport.redirectUntyped(filesUrl(conduit, root, directory, refused));
        } catch (DomainRefusal refused) {
            HohenheimFlash.error(conduit, refused.shown());
            return HandlerSupport.redirectUntyped(filesUrl(conduit, root, directory, null));
        }
        String url = filesUrl(conduit, root, directory, null);
        return HandlerSupport.redirectUntyped(run == null ? url : RouteLocation.with(url, CmsEndpoints.RUN_PARAM, run));
    }

    // -- API lane -------------------------------------------------------------

    private static void initApiLane() {
        HohenheimEndpoints.API_INSTANCE_FILES.setHandler(conduit -> {
            Row instance = apiInstance(conduit);
            if (instance == null) {
                return null;
            }
            int instanceId = instance.get(InstanceModel.ID);
            try {
                InstanceFiles.Listing listing = new InstanceFiles()
                    .list(FileRoot.app(instanceId), conduit.getQueryParam("path"));
                List<Map<String, Object>> entries = new ArrayList<>();
                for (InstanceFiles.Entry entry : listing.entries()) {
                    Map<String, Object> projection = new LinkedHashMap<>();
                    projection.put("name", entry.name());
                    projection.put("path", entry.path());
                    projection.put("kind", entry.kind());
                    projection.put("size", entry.size());
                    projection.put("modified", entry.modified());
                    projection.put("mode", entry.mode());
                    projection.put("managed", entry.managed());
                    entries.add(projection);
                }
                return ApiConduits.json(Map.of("id", instanceId, "path", listing.path(),
                    "volumes", listing.volumeRoots(), "entries", entries));
            } catch (Violations refused) {
                return ApiConduits.refusal(conduit, refused);
            }
        });

        HohenheimEndpoints.API_INSTANCE_FILE_CONTENT.setHandler(conduit -> {
            Row instance = apiInstance(conduit);
            if (instance == null) {
                return null;
            }
            int instanceId = instance.get(InstanceModel.ID);
            String path = conduit.getQueryParam("path");
            try {
                if (path == null || path.isEmpty()) {
                    throw InstanceFilePath.refused(new InstanceFiles().volumeRoots(FileRoot.app(instanceId)));
                }
                HandlerSupport.download(conduit, "application/octet-stream", PosixPaths.nameOf(path),
                    new InstanceFiles().read(FileRoot.app(instanceId), path));
                return null;
            } catch (Violations refused) {
                return ApiConduits.refusal(conduit, refused);
            }
        });

        HohenheimEndpoints.API_INSTANCE_FILE_WRITE.setHandler(conduit -> {
            Row instance = apiInstance(conduit);
            if (instance == null) {
                return null;
            }
            int instanceId = instance.get(InstanceModel.ID);
            Map<String, Object> form = FormSubmissionRawValues.fromConduit(conduit);
            String path = string(form, "path");
            try {
                new FileVerbs().write(FileRoot.app(instanceId), path, contentOf(form));
            } catch (Violations refused) {
                return ApiConduits.refusal(conduit, refused);
            }
            return ApiConduits.json(Map.of("id", instanceId, "path", path, "status", "written"));
        });

        HohenheimEndpoints.API_INSTANCE_FILE_ACTION.setHandler(conduit -> {
            Row instance = apiInstance(conduit);
            if (instance == null) {
                return null;
            }
            int instanceId = instance.get(InstanceModel.ID);
            Map<String, Object> form = FormSubmissionRawValues.fromConduit(conduit);
            String action = string(form, "action");
            String path = string(form, "path");
            try {
                perform(FileRoot.app(instanceId), action, form, path);
            } catch (Violations refused) {
                return ApiConduits.refusal(conduit, refused);
            }
            return ApiConduits.json(Map.of("id", instanceId, "path", path, "action", action));
        });

        HohenheimEndpoints.API_INSTANCE_VOLUME_PUT.setHandler(conduit -> {
            Row instance = apiInstance(conduit);
            if (instance == null) {
                return null;
            }
            return putIntoVolume(conduit, instance);
        });
    }

    /**
     * The volume put: the operation's refusal on the app (its gate, then {@code files.write}) before the volume is
     * looked up, its whole preflight before a byte of the body is read, then the body streamed to a spool file under
     * the file manager's cap and the operation invoked.
     *
     * @return the answer, or null when the response has already been ended
     */
    private static @Nullable ActionResult<Object> putIntoVolume(@NonNull Conduit conduit, @NonNull Row instance) {
        AccessContext ctx = AccessContext.of(conduit);
        int instanceId = instance.get(InstanceModel.ID);
        DomainRefusal withheld = VolumeFileOperations.refusalOnApp(ctx, instanceId);
        if (withheld != null) {
            return ApiConduits.refusal(conduit, withheld, instance);
        }
        String name = trimmed(conduit.getQueryParam("name"));
        Row volume = name.isEmpty() ? null : Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.INSTANCE_ID.eq(instanceId))
            .where(InstanceVolumeModel.NAME.eq(name))
            .first();
        if (volume == null || !(conduit instanceof HttpConduit http)) {
            conduit.notFound();
            return null;
        }
        String path = trimmed(conduit.getQueryParam("path"));
        Path upload = null;
        try {
            OperationPipeline.validate(putRequest(ctx, volume, path), VolumeOperations.PUT_FORM.entryNames());
            InstanceFiles.putPath(instanceId, String.valueOf((Object) volume.get(InstanceVolumeModel.CONTAINER_PATH)),
                path);
            upload = Files.createTempFile("hohenheim-volume-put", ".part");
            long bytes = http.streamBodyTo(upload, InstanceFiles.maxFileBytes());
            OperationPipeline.invoke(putRequest(ctx, volume, path).attachment(VolumeFileOperations.UPLOAD, upload));
            return ApiConduits.json(Map.of("id", instanceId, "volume", name, "path", path, "bytes", bytes,
                "status", "written"));
        } catch (RequestBodyTooLargeException tooLarge) {
            return ApiConduits.refusal(conduit, Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_too_large")
                .withArg("bytes", InstanceFiles.maxFileBytes())));
        } catch (Violations refused) {
            return ApiConduits.refusal(conduit, refused);
        } catch (DomainRefusal refused) {
            return ApiConduits.refusal(conduit, refused, instance);
        } catch (IOException unspooled) {
            Blast.log("FILES: the upload could not be spooled:", HohenheimViolations.reasonOf(unspooled));
            return ApiConduits.refusal(conduit, Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_failed")));
        } finally {
            if (upload != null) {
                FileTrees.deleteQuietly(upload);
            }
        }
    }

    private static @NonNull OperationRequest<Row, VolumeOperations.Placement, Void> putRequest(
            @NonNull AccessContext ctx, @NonNull Row volume, @NonNull String path) {
        return OperationRequest.of(VolumeOperations.PUT_FILE, ZenitPlacementSurface.HTTP_API)
            .caller(ctx)
            .subjects(List.of(volume))
            .form(Map.of(VolumeOperations.FILE_PATH.getName(), path));
    }

    // -- the ONE dispatch both lanes share ------------------------------------

    /**
     * The form's action names, mapped onto the shared {@link FileVerbs} (which perform AND
     * record), so the HTML form and the API call cannot drift on what an action means.
     *
     * @throws Violations {@code files_unknown_action} for anything not named here
     */
    private static void perform(@NonNull FileRoot root, @NonNull String action, @NonNull Map<String, Object> form,
                                @NonNull String path) {
        FileVerbs verbs = new FileVerbs();
        switch (action) {
            case "save" -> verbs.save(root, path, contentOf(form));
            case "upload" -> verbs.upload(root, path, uploadOf(form));
            case "mkdir" -> verbs.makeDirectory(root, path);
            case "rename" -> verbs.rename(root, path, string(form, "target"));
            case "delete" -> verbs.delete(root, path);
            default -> throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_unknown_action"));
        }
    }

    /**
     * The bytes a write carries: an uploaded multipart part when there is one, else the
     * submitted text -- the "save" action and the automation API's write route, which
     * accept both shapes.
     *
     * AIDEV-NOTE: the SIZE cap is NOT applied here. The framework's HTTP layer already
     * refuses an over-limit body during the read (readNBytes + an explicit over-read probe,
     * never a truncation), and InstanceFiles re-checks the decoded length against
     * hohenheim.files.max_file_kb BEFORE a single byte is handed to a driver. Adding a
     * third check here that ran AFTER the body was buffered would be the shape this
     * codebase hunts: a bound that looks enforced and is actually a post-hoc measurement.
     */
    static byte @NonNull [] contentOf(@NonNull Map<String, Object> form) {
        DominoFile uploaded = uploadedFile(form);
        if (uploaded != null && uploaded.getSize() > 0) {
            return uploaded.getBytes();
        }
        return string(form, "content").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * The "upload" lane: the selected file's bytes, or a REFUSAL when no file was chosen.
     *
     * AIDEV-NOTE: the upload form never sends a {@code content} field, so the old shared
     * fallback turned "Upload" pressed with no file selected into a write of ZERO bytes
     * over whatever lived at that path. A browser submits an unselected file input as a
     * part with an empty filename; a chosen empty file keeps its name and is a legitimate
     * (empty) upload.
     *
     * Package-private so the lane's own test can drive it without an HTTP stack.
     *
     * @throws Violations {@code files_upload_missing} when no file part was chosen
     */
    static byte @NonNull [] uploadOf(@NonNull Map<String, Object> form) {
        DominoFile uploaded = uploadedFile(form);
        if (uploaded == null) {
            throw Violations.ofForm(
                HohenheimMicrocopy.VIOLATIONS.of("files_upload_missing"));
        }
        return uploaded.getBytes();
    }

    /** The submitted {@code file} part, or null when none was chosen. */
    private static @Nullable DominoFile uploadedFile(@NonNull Map<String, Object> form) {
        Object file = form.get("file");
        if (file instanceof List<?> list && !list.isEmpty()) {
            file = list.get(0);
        }
        if (!(file instanceof DominoFile uploaded)) {
            return null;
        }
        String name = uploaded.getName();
        boolean chosen = (name != null && !name.isBlank()) || uploaded.getSize() > 0;
        return chosen ? uploaded : null;
    }

    // -- plumbing -------------------------------------------------------------

    /**
     * Resolve the route's instance for an API caller: absent, trashed, generated and
     * not-permitted are ONE 404 ({@link InstanceFiles#reachableInstance}, the scope SFTP
     * reaches too), and a session principal is refused outright (the HTML routes are not the
     * automation API -- that is what makes csrfExempt safe here).
     *
     * @return the row, or null when the response has already been ended
     */
    private static @Nullable Row apiInstance(@NonNull Conduit conduit) {
        AccessContext ctx = ApiConduits.requireKey(conduit);
        if (ctx == null) {
            return null;
        }
        Integer instanceId = conduit.getParameter(HohenheimEndpoints.INSTANCE_ID);
        Row row = instanceId == null ? null : InstanceFiles.reachableInstance(ctx, instanceId);
        if (row == null) {
            conduit.notFound();
            return null;
        }
        return row;
    }

    /**
     * The Files tab URL for a directory, stashing any refusal as a flash toast first.
     *
     * AIDEV-NOTE: the destination is USUALLY the submitted _return, which ReturnTarget
     * hands back as a typed ReturnPath; the FALLBACK is built from the typed
     * route. Either way the directory is set through {@link RouteLocation#with} on the
     * declared {@link HohenheimParams#FILES_PATH}, which REPLACES a {@code path=} the
     * captured page already carried -- appending used to put the parameter in the URL
     * twice, and which one a reader honoured was up to the reader. The refusal does NOT
     * ride the URL: it is a notification, so it rides the session flash.
     */
    private static @NonNull String filesUrl(@NonNull Conduit conduit, @NonNull FileRoot root,
                                            @NonNull String directory,
                                            @Nullable Violations refused) {
        if (refused != null) {
            HohenheimFlash.error(conduit, HandlerSupport.violationMessage(refused));
        }
        String base = ReturnPath.pathOr(ReturnTarget.readPath(conduit),
            CmsRoutes.subpage(HohenheimSlugs.ADMIN, switch (root) {
                case FileRoot.App app -> HohenheimSlugs.INSTANCES;
                case FileRoot.Site site -> HohenheimSlugs.SITES;
                case FileRoot.Folder folder -> HohenheimSlugs.SHARED_FOLDERS;
                case FileRoot.Backup backup -> HohenheimSlugs.INSTANCE_BACKUPS;
            }, root.recordId(), HohenheimSlugs.Tab.FILES).toUrl());
        return RouteLocation.with(base, HohenheimParams.FILES_PATH,
            directory.isEmpty() ? null : directory);
    }

    /** @return the parent directory as the route's directory value, empty for a top-level path */
    private static @NonNull String parentOf(@NonNull String path) {
        String parent = PosixPaths.parentOf(path);
        return parent.equals("/") ? "" : parent;
    }

    /**
     * The submitted value as is.
     *
     * AIDEV-NOTE: deliberately NOT {@code HandlerSupport.submittedString}, which trims: a
     * file path or file content with leading or trailing whitespace is a different path or
     * a different file.
     */
    private static @NonNull String string(@NonNull Map<String, Object> form, @NonNull String name) {
        Object value = form.get(name);
        if (value instanceof List<?> list) {
            value = list.isEmpty() ? null : list.get(0);
        }
        return value == null ? "" : String.valueOf(value);
    }
}
