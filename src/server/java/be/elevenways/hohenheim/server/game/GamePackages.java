package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimWidgets;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.instance.EnvironmentWhen;
import be.elevenways.hohenheim.server.instance.FileFormat;
import be.elevenways.hohenheim.server.instance.FileFormats;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.OwnedFilePart;
import be.elevenways.hohenheim.server.instance.OwnedFileParts;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.dry.ParserInputException;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.key.IdentifierKey;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.typed.Tree;
import be.elevenways.protoblast.common.typed.TypedFormatException;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.data.RecordSourceRegistry;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.generation.StoredGenerations;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * THE home of game packages: the document's reading and its refusals (at save, naming the line), which package an
 * app draws from, and what a package builds on.
 *
 * AIDEV-NOTE: a package is the TEXT of settings key {@link #SETTING}: on a template (every app made from it draws from
 * it, so a replaced package reaches them all; {@code InstanceTemplates} does not copy it onto a new app), or on an app
 * of its own (a template-less app). An app's own wins. The text is parsed once per distinct text ({@link #parse}'s
 * memo), never per read. A stored text that no longer reads (a protocol this build dropped) is no package: the app
 * draws nothing from it and the log says why, once per text.
 * AIDEV-NOTE: a package may build on another ({@link #EXTENDS}: a starter's name or a template's code). It is read
 * merged over its parent's, the parent's CURRENT text: the memo is keyed by the child's text and every parent text it
 * read. The parents named are held per process only while the templates' stored generation (StoredGenerations, which
 * every committed template write advances, a linked install's and another node's included) stays what it was when
 * they were read, and never inside a transaction, so a changed parent reaches its children at once on every node.
 * AIDEV-NOTE: ONE check, the model's own ({@link #installLineage}): every writer of a template or an app (form, tool,
 * import, raw save, seeder) has its package judged before its validation, its own text with itself in the chain (a
 * cycle, an unknown parent, a chain deeper than {@link #MAX_DEPTH}, refused on the line of {@code "extends"}). A
 * template's changed or removed package is judged against every package building on it: a change that would leave
 * one unreadable (a dropped entry its {@code remove} names, a removed parent) is refused naming them, so no running
 * A text stored and unchanged is not judged again.
 * AIDEV-NOTE: a parent is resolved for its WRITER: a tenant's new or changed text names only a template its writer may
 * read (the template source's reference scope, {@link #writersTemplates}); an unreadable one is refused in the words
 * of a missing one, so no code is probed. Once stored, the merge is the server's: a reader of the child who cannot
 * read the parent still draws it.
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GamePackages {

    /** The settings key a template or an app holds its package's text under. */
    public static final String SETTING = "game_package";

    /** The member naming the package a package builds on. */
    public static final String EXTENDS = "extends";

    /** The member naming what a package drops of the one it builds on, by section. */
    public static final String REMOVE = "remove";

    /** The most packages a package builds on in a row. */
    public static final int MAX_DEPTH = 4;

    /** The longest package text a template or an app may hold, in characters. */
    public static final int MAX_TEXT = 65_536;

    /** The name of one of an app's folders (volumes) a package names. */
    public static final Pattern VOLUME_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");

    /** @return whether {@code file} is a path inside one folder: relative, never leaving it, one line */
    public static boolean insideFolder(@NonNull String file) {
        return !file.isEmpty() && !file.startsWith("/") && !file.endsWith("/") && !file.contains("//")
            && List.of(file.split("/")).stream().noneMatch(step -> step.equals("..") || step.equals("."))
            && GameInputKind.TEXT.admits(file);
    }

    /**
     * The most entries a package holds per section, so one package's round stays bounded however it is written.
     * AIDEV-NOTE: asks are few on purpose: a round asks them one after another inside {@code InstanceFigures}'s round
     * wait, holding one of the shared probe permits.
     */
    private static final Map<String, Integer> MOST = Map.of("asks", 4, "facts", 32, "actions", 32, "cards", 16,
        "lists", 4, "commands", 16, "proxy_secret", 8, "files", 8);

    /** A package's own members; {@link #EXTENDS} and {@link #REMOVE} are a child's only. */
    private static final List<String> MEMBERS = List.of("v", "name", "headline", "asks", "facts", "actions", "cards",
        "lists", "commands", "proxy", "proxy_secret", "files", "snapshot");

    /** The most lines a package's snapshot sends before it, and after it. */
    private static final int MOST_SNAPSHOT_LINES = 4;

    /** How long a snapshot's {@code wait} may take unless the package says otherwise, and the most it may say. */
    private static final Duration SNAPSHOT_WAIT = Duration.ofSeconds(30);
    private static final Duration MOST_SNAPSHOT_WAIT = Duration.ofSeconds(300);

    /** The sections whose entries are keyed by their name, merged entry by entry. */
    private static final List<String> KEYED_SECTIONS = List.of("asks", "facts", "actions", "lists");

    /** The parents named so far by their spelling, with the stored generation of the templates they were read at. */
    private static volatile HeldParents parents = new HeldParents(-1L, new ConcurrentHashMap<>());

    /** Parsed documents by text, so a package that builds on another is not parsed again per read. */
    private static final Map<String, Object> TREES = new ConcurrentHashMap<>();

    private static volatile boolean lineageInstalled;

    /** The lease key every write deciding on a package lineage holds until its transaction ends. */
    private static final String LINEAGE_KEY = "hohenheim.game_package_lineage";

    /** The one document version this build reads. */
    public static final int FORMAT_VERSION = 1;

    /** The most distinct texts held parsed at once; past it the memo starts over. */
    private static final int MEMO_LIMIT = 64;

    private static final Map<String, GamePackage> MEMO = new ConcurrentHashMap<>();

    private static final IdentifierKey<Map<Integer, GamePackage>> TEMPLATES =
        IdentifierKey.of("hohenheim", "game_package_templates");

    private static final Pattern HOLE = Pattern.compile("\\{([a-z_]+)}");

    /** The spelling of an app variable's name, which a setting naming one must hold. */
    private static final String VARIABLE_NAME = "^[A-Z][A-Z0-9_]*$";

    /** The stored texts already logged as unreadable, so each is logged once. */
    private static final Set<String> UNREADABLE = ConcurrentHashMap.newKeySet();

    private GamePackages() {
    }

    /** The settings field of a kind whose apps may carry a package; the package is judged by its model's write. */
    public static @NonNull TextField field() {
        return TextField.builder().name(SETTING)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(SETTING))
            .help(HohenheimMicrocopy.HELP.of(SETTING))
            .build();
    }

    /**
     * @return the package the text declares
     * @throws Violations naming {@link #SETTING} and the line at fault
     */
    public static @NonNull GamePackage parse(@NonNull String text) {
        try {
            return read(text);
        } catch (Refused refused) {
            throw Violations.ofField(SETTING, null, refused.words);
        }
    }

    private static @NonNull GamePackage read(@NonNull String text) {
        return read(text, Map.of(), null);
    }

    /**
     * @param overrides template texts standing in for what is stored, by template id: a template's save judged with
     *                  its own new text in the chain
     * @param writerReads which templates the writer may name as the direct parent, null for any
     */
    private static @NonNull GamePackage read(@NonNull String text, @NonNull Map<Integer, String> overrides,
                                             @Nullable Predicate<Integer> writerReads) {
        if (text.length() > MAX_TEXT) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_too_large")
                .withArg("size", text.length()).withArg("limit", MAX_TEXT));
        }
        Reading reading = new Reading(text, overrides, writerReads);
        // The key is the text and every parent text it was merged over, so a changed parent is a new key.
        String key = reading.lineageKey();
        if (!overrides.isEmpty() || writerReads != null) {
            return reading.read();
        }
        GamePackage held = MEMO.get(key);
        if (held != null) {
            return held;
        }
        GamePackage parsed = reading.read();
        if (MEMO.size() >= MEMO_LIMIT) {
            MEMO.clear();
        }
        MEMO.put(key, parsed);
        return parsed;
    }

    /**
     * Installs THE check of a package's text, on the model's own validation: a template's and an app's own package is
     * judged on every write that changes it, and a template whose package changes or goes is judged against every
     * package building on it.
     */
    public static synchronized void installLineage() {
        if (lineageInstalled) {
            return;
        }
        lineageInstalled = true;
        // The check reads the lineage and the save writes beside it: one transaction each, held below (holdLineage).
        InstanceTemplateModel.SCHEMA.saveAtomically();
        InstanceModel.SCHEMA.saveAtomically();
        InstanceTemplateModel.SCHEMA.addBeforeValidateHook(context -> judgeWrite(context.getRow(),
            InstanceTemplateModel.SETTINGS.getName(), InstanceTemplateModel.ID.getName(), true));
        InstanceModel.SCHEMA.addBeforeValidateHook(context -> judgeWrite(context.getRow(),
            InstanceModel.SETTINGS.getName(), InstanceModel.ID.getName(), false));
        // The template's own copy of a file its package owns a part of is where the owned keys must have a place.
        InstanceTemplateFileModel.SCHEMA.addBeforeWriteHook(context -> {
            Row file = context.getRow();
            if (file == null || !(file.isWritten(InstanceTemplateFileModel.CONTENT)
                    || file.isWritten(InstanceTemplateFileModel.CONTAINER_PATH))) {
                return;
            }
            Row stored = StoredRows.of(Models.get(InstanceTemplateFileModel.class), file);
            Row template = file.afterWrite(InstanceTemplateFileModel.TEMPLATE_ID, stored) instanceof Integer id
                ? Models.get(InstanceTemplateModel.class).findById(id) : null;
            GamePackage declared = template == null ? null : ofTemplate(template);
            Object path = file.afterWrite(InstanceTemplateFileModel.CONTAINER_PATH, stored);
            Object content = file.afterWrite(InstanceTemplateFileModel.CONTENT, stored);
            if (template != null && declared != null && path instanceof String at) {
                requirePlaced(declared, InstanceTemplates.declaredPaths(template.get(InstanceTemplateModel.ID)),
                    Map.of(at, content == null ? "" : String.valueOf(content)), "content");
            }
        });
        InstanceTemplateModel.SCHEMA.addBeforeRemoveHook(context -> {
            Map<Integer, String> gone = new HashMap<>();
            for (Object key : context.doomedPrimaryKeys()) {
                if (key instanceof Integer templateId) {
                    gone.put(templateId, "");
                }
            }
            holdLineage();
            List<String> broken = brokenBy(gone);
            if (!broken.isEmpty()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("game_package_parent_removed")
                    .withArg("children", String.join(", ", broken)));
            }
        });
    }

    /**
     * Holds the lineage until the writing transaction ends, so a rival write deciding on the same lineage (a base's
     * change beside a package building on it) waits for this one's commit and is judged against what it wrote.
     *
     * AIDEV-NOTE: one key for every lineage: a write that decides on it is rare (a package changed, a new one building
     * on another), and which packages a change reaches is what the hold must not have to know beforehand. On a
     * single-writer engine the open write transaction already excludes rivals (Leases.holdUntilTransactionEnds).
     *
     * @throws DomainRefusal (IN_PROGRESS) when a rival held it for the whole wait
     */
    private static void holdLineage() {
        Datasource datasource = Models.get(InstanceTemplateModel.class).getResolvedDatasource();
        if (!Leases.holdUntilTransactionEnds(datasource, LINEAGE_KEY, Leases.DEFAULT_WAIT_SECONDS)) {
            throw new DomainRefusal(ZenitRefusalReason.IN_PROGRESS,
                "another write deciding on a game package lineage held it past the wait");
        }
    }

    /**
     * Judges one written row's package: its own text with itself in the chain, then, for a template, what the change
     * does to the packages building on it. A text stored and unchanged is left as it stands; an app's stored text is
     * read only when its own text does not read, so an app's ordinary write asks nothing more.
     *
     * @throws Violations on the package's settings entry
     */
    private static void judgeWrite(@Nullable Row row, @NonNull String settings, @NonNull String idName,
                                   boolean template) {
        if (row == null || !row.has(settings)) {
            return;
        }
        String text = textIn(RawValues.map(row.get(settings)));
        Integer id = row.get(idName) instanceof Integer known ? known : null;
        String entry = settings + "." + SETTING;
        Predicate<Integer> writerReads = buildsOn(text) ? writersTemplates() : null;
        if (!template) {
            if (text == null) {
                return;
            }
            boolean judged = writerReads != null && (id == null || !text.equals(storedText(false, id)));
            if (judged) {
                holdLineage();
            }
            try {
                read(text, Map.of(), judged ? writerReads : null);
            } catch (Refused refused) {
                if (judged || id == null || !text.equals(storedText(false, id))) {
                    throw Violations.ofField(entry, null, refused.words);
                }
            }
            return;
        }
        if (id != null && Objects.equals(text, storedText(true, id))) {
            return;
        }
        holdLineage();
        if (text != null) {
            GamePackage parsed;
            try {
                parsed = read(text, id != null ? Map.of(id, text) : Map.of(), writerReads);
            } catch (Refused refused) {
                throw Violations.ofField(entry, null, refused.words);
            }
            if (id != null) {
                Map<String, String> files = new HashMap<>();
                for (Row file : Models.get(InstanceTemplateFileModel.class).findByTemplateId(id)) {
                    Object content = file.get(InstanceTemplateFileModel.CONTENT);
                    files.put(file.get(InstanceTemplateFileModel.CONTAINER_PATH),
                        content == null ? "" : String.valueOf(content));
                }
                requirePlaced(parsed, InstanceTemplates.declaredPaths(id), files, entry);
            }
        }
        if (id != null) {
            List<String> broken = brokenBy(Map.of(id, text == null ? "" : text));
            if (!broken.isEmpty()) {
                throw Violations.ofField(entry, null, HohenheimMicrocopy.VIOLATIONS.of("game_package_children")
                    .withArg("children", String.join(", ", broken)));
            }
        }
    }

    /**
     * Refuses a part whose owned keys the owner's own copy of its file gives no place to: a carry would skip them
     * without a word. A file the owner has no copy of, or one that does not read, is judged at staging.
     *
     * @param mounts the owner's volumes, each name to its container path
     * @param files  per container path, the content of the owner's own copy of that file
     * @throws Violations {@code game_package_part_placeless} on {@code field}, naming the file and the keys
     */
    private static void requirePlaced(@NonNull GamePackage declared, @NonNull Map<String, String> mounts,
                                      @NonNull Map<String, String> files, @NonNull String field) {
        for (OwnedFilePart part : declared.ownedParts()) {
            String root = OwnedFileParts.volumeRoot(mounts, part.volume());
            String path = root == null ? null : part.pathUnder(root);
            String content = path == null ? null : files.get(path);
            if (content == null) {
                continue;
            }
            List<String> placeless;
            try {
                placeless = part.format().placeless(content, part.owns());
            } catch (FileFormat.Unreadable unreadable) {
                continue;
            }
            if (!placeless.isEmpty()) {
                throw Violations.ofField(field, null, HohenheimMicrocopy.VIOLATIONS.of("game_package_part_placeless")
                    .withArg("path", path).withArg("keys", String.join(", ", placeless)));
            }
        }
    }

    /**
     * @return which templates the work in flight may name as a parent, by id: null for the operator's and the
     *         system's, which may name any; work with no caller names none
     */
    private static @Nullable Predicate<Integer> writersTemplates() {
        if (TenantWrites.actsAsOperator()) {
            return null;
        }
        AccessContext writer = TenantWrites.acting();
        RecordSource<?> source = RecordSourceRegistry.INSTANCE.byId(InstanceTemplateModel.MODEL_ID);
        return templateId -> writer != null && source != null
            && !source.readableAmong(writer, List.of(templateId)).isEmpty();
    }

    /** @return the package text stored on the row, null for none or no row */
    private static @Nullable String storedText(boolean template, int id) {
        Row stored = template
            ? Models.get(InstanceTemplateModel.class).find().noCache().withoutFindHooks()
                .where(InstanceTemplateModel.ID.eq(id)).first()
            : Models.get(InstanceModel.class).find().noCache().withoutFindHooks().where(InstanceModel.ID.eq(id))
                .first();
        return stored == null ? null : textIn(RawValues.map(stored.get(template ? InstanceTemplateModel.SETTINGS
            : InstanceModel.SETTINGS)));
    }

    /**
     * @param changed template texts standing in for what is stored, by template id; "" for a package that goes
     * @return the names of the templates and apps (trashed ones included) whose package reads now and would not read
     *         with these changes, in id order
     */
    private static @NonNull List<String> brokenBy(@NonNull Map<Integer, String> changed) {
        List<String> broken = new ArrayList<>();
        for (Row template : Models.get(InstanceTemplateModel.class).find().noCache().withoutFindHooks()
                .orderBy(InstanceTemplateModel.ID, SortOrder.ASC).all()) {
            if (!changed.containsKey((Integer) template.get(InstanceTemplateModel.ID))
                    && breaks(textIn(RawValues.map(template.get(InstanceTemplateModel.SETTINGS))), changed)) {
                broken.add(String.valueOf((Object) template.get(InstanceTemplateModel.NAME)));
            }
        }
        for (Row app : Models.get(InstanceModel.class).find().noCache().withoutFindHooks()
                .orderBy(InstanceModel.ID, SortOrder.ASC).all()) {
            if (breaks(textIn(InstanceModel.settingsOf(app)), changed)) {
                broken.add(InstanceModel.nameOf(app));
            }
        }
        return broken;
    }

    /**
     * @return whether the text's document names a parent, read from its parsed members and never from its spelling
     *         (an escaped key builds on one too); false for none and for a text that does not parse
     */
    private static boolean buildsOn(@Nullable String text) {
        if (text == null) {
            return false;
        }
        try {
            return tree(text) instanceof Map<?, ?> root && root.get(EXTENDS) != null;
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /** @return whether a package that reads now would not read with these template texts in its chain */
    private static boolean breaks(@Nullable String text, @NonNull Map<Integer, String> changed) {
        if (!buildsOn(text)) {
            return false;
        }
        try {
            read(text);
        } catch (Refused already) {
            // Unreadable before this change too: not this change's doing, and its log line says why.
            return false;
        }
        try {
            read(text, changed, null);
            return false;
        } catch (Refused now) {
            return true;
        }
    }

    /**
     * The parents named so far, valid while the templates' stored generation is {@code generation}.
     *
     * @param byName each spelling's parent; a spelling naming none holds a parent with an empty identity
     */
    private record HeldParents(long generation, @NonNull Map<String, Parent> byName) {}

    /**
     * One parent as its spelling names it: a starter's package by its name, else a template by its code.
     *
     * @param identity   what it is, the same however it is spelled: a chain naming one twice is a cycle
     * @param templateId the template holding it, null for a starter's
     * @param text       its text, null when the template holds none
     */
    private record Parent(@NonNull String identity, @Nullable Integer templateId, @Nullable String text) {}

    /**
     * @return the parent {@code name} names, null for none this server has: a starter's at once, it being code and
     *         never stored; else inside a transaction always read (it may have written a template), else held while
     *         the templates' stored generation stays the one read with it
     *
     * AIDEV-NOTE: the starter comes first so that a package building on one (the Velocity backend's) costs no read,
     * not even the generation's: the list's live column reads every template's package in its one query.
     */
    private static @Nullable Parent parentNamed(@NonNull String name) {
        String starter = GameTemplateSeeder.starterPackage(name);
        if (starter != null) {
            return new Parent("starter:" + name, null, starter);
        }
        Datasource datasource = Models.get(InstanceTemplateModel.class).getResolvedDatasource();
        if (datasource.hasActiveTransaction()) {
            return templateNamed(name);
        }
        long generation = StoredGenerations.current(Models.get(InstanceTemplateModel.class), datasource);
        HeldParents held = parents;
        if (held.generation() != generation) {
            held = new HeldParents(generation, new ConcurrentHashMap<>());
            parents = held;
        }
        Parent known = held.byName().get(name);
        if (known != null) {
            return known.identity().isEmpty() ? null : known;
        }
        Parent found = templateNamed(name);
        if (held.byName().size() < MEMO_LIMIT) {
            held.byName().put(name, found == null ? new Parent("", null, null) : found);
        }
        return found;
    }

    /** @return the template {@code name} names by its code, read uncached; null for none */
    private static @Nullable Parent templateNamed(@NonNull String name) {
        String key = RecordCodes.keyOfCode(InstanceTemplateModel.MODEL_ID, name);
        Integer id = key == null ? null : idOf(key);
        Row template = id == null ? null : Models.get(InstanceTemplateModel.class).find().noCache()
            .withoutFindHooks().where(InstanceTemplateModel.ID.eq(id)).first();
        if (template == null) {
            return null;
        }
        return new Parent("template:" + id, id, textIn(RawValues.map(template.get(InstanceTemplateModel.SETTINGS))));
    }

    private static @Nullable Integer idOf(@NonNull String key) {
        try {
            return Integer.valueOf(key);
        } catch (NumberFormatException notAnId) {
            return null;
        }
    }

    /** @return the text parsed, once per distinct text; a syntax error is thrown for its reading to word */
    private static @Nullable Object tree(@NonNull String text) {
        Object held = TREES.get(text);
        if (held != null) {
            return held;
        }
        Object parsed = Zenit.DRY.parse(text);
        if (parsed != null) {
            if (TREES.size() >= MEMO_LIMIT) {
                TREES.clear();
            }
            TREES.put(text, parsed);
        }
        return parsed;
    }

    /** @return the package an app draws from, null for none */
    public static @Nullable GamePackage of(@NonNull Row instance) {
        Integer templateId = textIn(InstanceModel.settingsOf(instance)) == null
            ? instance.get(InstanceModel.TEMPLATE_ID) : null;
        return of(instance, templateId == null ? Map.of() : templatesOf(Set.of(templateId)));
    }

    /**
     * The package an app draws from, its template's looked up in {@code templates} instead of read, so a page drawing
     * many apps reads its templates once ({@link #templates}).
     */
    public static @Nullable GamePackage of(@NonNull Row instance, @NonNull Map<Integer, GamePackage> templates) {
        String own = textIn(InstanceModel.settingsOf(instance));
        if (own != null) {
            return readable(own);
        }
        return instance.get(InstanceModel.TEMPLATE_ID) instanceof Integer templateId ? templates.get(templateId)
            : null;
    }

    /** @return every template's package by template id, read once per request (one query) */
    public static @NonNull Map<Integer, GamePackage> templates(@Nullable Conduit conduit) {
        return conduit == null ? loadTemplates() : conduit.memo(TEMPLATES, GamePackages::loadTemplates);
    }

    private static @NonNull Map<Integer, GamePackage> loadTemplates() {
        Map<Integer, GamePackage> packages = new HashMap<>();
        for (Row template : Models.get(InstanceTemplateModel.class).findAll()) {
            GamePackage read = ofTemplate(template);
            if (read != null) {
                packages.put(template.get(InstanceTemplateModel.ID), read);
            }
        }
        return packages;
    }

    /** @return the package each app draws from, by app id, its templates read in one query; apps without none */
    public static @NonNull Map<Integer, GamePackage> of(@NonNull Collection<Row> instances) {
        Set<Integer> templateIds = new LinkedHashSet<>();
        for (Row instance : instances) {
            if (textIn(InstanceModel.settingsOf(instance)) == null
                    && instance.get(InstanceModel.TEMPLATE_ID) instanceof Integer templateId) {
                templateIds.add(templateId);
            }
        }
        Map<Integer, GamePackage> templates = templateIds.isEmpty() ? Map.of() : templatesOf(templateIds);
        Map<Integer, GamePackage> packages = new HashMap<>();
        for (Row instance : instances) {
            GamePackage read = of(instance, templates);
            if (read != null) {
                packages.put(instance.get(InstanceModel.ID), read);
            }
        }
        return packages;
    }

    /** @return the packages of these templates by template id, read in one query; templates without none */
    private static @NonNull Map<Integer, GamePackage> templatesOf(@NonNull Set<Integer> templateIds) {
        Map<Integer, GamePackage> packages = new HashMap<>();
        for (Row template : Models.get(InstanceTemplateModel.class).find()
                .where(InstanceTemplateModel.ID.in(templateIds)).all()) {
            GamePackage read = ofTemplate(template);
            if (read != null) {
                packages.put(template.get(InstanceTemplateModel.ID), read);
            }
        }
        return packages;
    }

    /** @return the package a template declares, null for none */
    public static @Nullable GamePackage ofTemplate(@NonNull Row template) {
        String text = textIn(RawValues.map(template.get(InstanceTemplateModel.SETTINGS)));
        return text == null ? null : readable(text);
    }

    private static @Nullable String textIn(@Nullable Map<String, ?> settings) {
        return settings != null && settings.get(SETTING) instanceof String text && !text.isBlank() ? text : null;
    }

    /** @return the stored text's package, null when it does not read; the log says why once per text */
    private static @Nullable GamePackage readable(@NonNull String text) {
        try {
            return read(text);
        } catch (Refused unreadable) {
            if (UNREADABLE.size() < MEMO_LIMIT && UNREADABLE.add(text)) {
                Blast.log("GAME PACKAGE: a stored package does not read:", unreadable.getMessage());
            }
            return null;
        }
    }

    /** A refusal carrying its words, turned into the field's violation by whoever asked. */
    private static final class Refused extends RuntimeException {

        private final transient @NonNull Microcopy words;

        Refused(@NonNull Microcopy words) {
            super(words.toString(), null, false, false);
            this.words = words;
        }
    }

    /**
     * One reading of one text: its shape read by protoblast's strict tree readers ({@link Tree}), every refusal placed
     * on the line of the entry it names, found in the text itself. A text building on another is read merged over its
     * parent's (the parent's own chain first), a refusal about the merge naming the line of the child's entry.
     */
    private static final class Reading {

        /** A path into the card list: its index, then the member of that card it names, if any. */
        private static final Pattern CARD_PATH = Pattern.compile("cards\\[(\\d+)](?:\\.([^.\\[]+))?");

        private final @NonNull String text;
        private final @NonNull Map<Integer, String> overrides;
        /** Which templates the writer may name as the direct parent, null for any. */
        private final @Nullable Predicate<Integer> writerReads;
        /** Every parent text the merge read, nearest first. */
        private final @NonNull List<String> parentTexts = new ArrayList<>();
        private @Nullable Map<String, Object> merged;
        private GamePackage.@Nullable Basis basis;

        Reading(@NonNull String text, @NonNull Map<Integer, String> overrides,
                @Nullable Predicate<Integer> writerReads) {
            this.text = text;
            this.overrides = overrides;
            this.writerReads = writerReads;
        }

        /**
         * @return the text alone for a package building on none (or one that does not read: {@link #read} says why),
         *         else the text and every parent text it merges over
         */
        @NonNull String lineageKey() {
            if (!buildsOn(this.text)) {
                return this.text;
            }
            Object own;
            try {
                own = tree(this.text);
            } catch (RuntimeException unreadable) {
                return this.text;
            }
            if (!(own instanceof Map<?, ?> root) || root.get(EXTENDS) == null) {
                return this.text;
            }
            try {
                this.merged = this.lineage(Tree.map(own, ""));
            } catch (TypedFormatException malformed) {
                throw this.malformed(malformed);
            }
            return this.text + '\u0000' + String.join("\u0000", this.parentTexts);
        }

        @NonNull GamePackage read() {
            Object parsed;
            try {
                parsed = tree(this.text);
            } catch (ParserInputException unreadable) {
                throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_syntax")
                    .withArg("line", Math.max(1, unreadable.line())).withArg("column", Math.max(1, unreadable.column()))
                    .withArg("reason", unreadable.reason()));
            } catch (RuntimeException unreadable) {
                throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_syntax").withArg("line", 1)
                    .withArg("column", 1).withArg("reason", unreadable.getClass().getSimpleName()));
            }
            try {
                if (parsed instanceof Map<?, ?> root && root.get(EXTENDS) != null) {
                    parsed = this.merged != null ? this.merged : this.lineage(Tree.map(parsed, ""));
                }
                return declared(parsed);
            } catch (TypedFormatException malformed) {
                throw this.malformed(malformed);
            }
        }

        private @NonNull Refused malformed(@NonNull TypedFormatException malformed) {
            return refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_form")
                .withArg("line", lineAt(malformed.path())).withArg("reason", malformed.getMessage()));
        }

        /**
         * @return this package's tree merged over its parent's: the parent's entries, less what {@link #REMOVE}
         *         names, then this package's, which win by name ({@code cards} by title, {@code commands} joined);
         *         what this package adds or changes is kept as its {@link GamePackage.Basis}
         */
        private @NonNull Map<String, Object> lineage(@NonNull Map<String, Object> root) {
            List<String> members = new ArrayList<>(MEMBERS);
            members.add(EXTENDS);
            members.add(REMOVE);
            Tree.onlyKeys(root, "", members.toArray(String[]::new));
            String parent = Tree.nonBlank(root.get(EXTENDS), EXTENDS);
            Map<String, Object> inherited = this.parentTree(root, new LinkedHashSet<>(), 1);
            Set<String> added = new LinkedHashSet<>();
            Set<String> changed = new LinkedHashSet<>();
            Map<String, Object> tree = this.overlay(inherited, root, added, changed);
            this.basis = new GamePackage.Basis(parent, inherited.get("name") instanceof String name ? name : parent,
                Set.copyOf(added), Set.copyOf(changed));
            return tree;
        }

        /**
         * @param seen  the parents walked so far: one named twice closes a cycle
         * @param depth how many parents in a row this one is
         * @return the whole tree of the package {@code child} builds on, its own chain merged
         */
        private @NonNull Map<String, Object> parentTree(@NonNull Map<String, Object> child, @NonNull Set<String> seen,
                                                        int depth) {
            String name = Tree.nonBlank(child.get(EXTENDS), EXTENDS);
            if (depth > MAX_DEPTH) {
                throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_depth").withArg("line", lineAt(EXTENDS))
                    .withArg("limit", MAX_DEPTH));
            }
            Parent parent = parentNamed(name);
            if (depth == 1 && parent != null && parent.templateId() != null && this.writerReads != null
                    && !this.writerReads.test(parent.templateId())) {
                // One the writer may not read answers as one that is not there.
                parent = null;
            }
            String parentText = parent == null ? null : parent.templateId() != null
                && this.overrides.containsKey(parent.templateId()) ? this.overrides.get(parent.templateId())
                : parent.text();
            // A blank stand-in is a package that goes: its children find no parent.
            if (parent == null || parentText == null || parentText.isBlank()) {
                throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_parent_missing")
                    .withArg("line", lineAt(EXTENDS)).withArg("parent", name));
            }
            if (!seen.add(parent.identity())) {
                throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_cycle").withArg("line", lineAt(EXTENDS))
                    .withArg("parent", name));
            }
            this.parentTexts.add(parentText);
            Map<String, Object> parentRoot;
            try {
                parentRoot = Tree.map(tree(parentText), EXTENDS);
            } catch (RuntimeException unreadable) {
                throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_parent_unreadable")
                    .withArg("line", lineAt(EXTENDS)).withArg("parent", name));
            }
            if (parentRoot.get(EXTENDS) == null) {
                return parentRoot;
            }
            return this.overlay(this.parentTree(parentRoot, seen, depth + 1), parentRoot, new LinkedHashSet<>(),
                new LinkedHashSet<>());
        }

        /**
         * @param added   gathers {@code section.name} of every entry the child declares that the parent has not
         * @param changed gathers those it declares in the parent's place
         * @return the parent's tree less what the child removes, then the child's entries over it
         */
        private @NonNull Map<String, Object> overlay(@NonNull Map<String, Object> parent,
                                                     @NonNull Map<String, Object> child, @NonNull Set<String> added,
                                                     @NonNull Set<String> changed) {
            Map<String, Object> merged = new LinkedHashMap<>(parent);
            merged.remove(EXTENDS);
            merged.remove(REMOVE);
            if (child.get(REMOVE) != null) {
                Map<String, Object> remove = Tree.map(child.get(REMOVE), REMOVE);
                Tree.onlyKeys(remove, REMOVE, "asks", "facts", "actions", "lists", "cards", "commands");
                for (String section : remove.keySet()) {
                    String at = Tree.child(REMOVE, section);
                    for (String name : Tree.stringList(remove, section, REMOVE)) {
                        if (!removed(merged, section, name)) {
                            throw unknown(at, name);
                        }
                    }
                }
            }
            for (Map.Entry<String, Object> member : child.entrySet()) {
                String key = member.getKey();
                if (EXTENDS.equals(key) || REMOVE.equals(key)) {
                    continue;
                }
                if (KEYED_SECTIONS.contains(key)) {
                    Map<String, Object> entries = new LinkedHashMap<>(merged.get(key) == null ? Map.of()
                        : Tree.map(merged.get(key), key));
                    for (Map.Entry<String, Object> entry : Tree.map(member.getValue(), key).entrySet()) {
                        (entries.containsKey(entry.getKey()) ? changed : added).add(key + "." + entry.getKey());
                        entries.put(entry.getKey(), entry.getValue());
                    }
                    merged.put(key, entries);
                } else if ("cards".equals(key)) {
                    List<Object> cards = new ArrayList<>(Tree.optionalList(merged, "cards", ""));
                    List<Object> own = Tree.optionalList(child, "cards", "");
                    for (int index = 0; index < own.size(); index++) {
                        String title = Tree.requiredString(Tree.map(own.get(index), Tree.index("cards", index)),
                            "title", Tree.index("cards", index));
                        int at = cardIndex(cards, title);
                        (at >= 0 ? changed : added).add("cards." + title);
                        if (at >= 0) {
                            cards.set(at, own.get(index));
                        } else {
                            cards.add(own.get(index));
                        }
                    }
                    merged.put(key, cards);
                } else if ("commands".equals(key)) {
                    List<String> commands = new ArrayList<>(Tree.stringList(merged, "commands", ""));
                    for (String command : Tree.stringList(child, "commands", "")) {
                        if (!commands.contains(command)) {
                            commands.add(command);
                            added.add("commands." + command);
                        }
                    }
                    merged.put(key, commands);
                } else {
                    merged.put(key, member.getValue());
                }
            }
            return merged;
        }

        /** @return whether {@code tree} held {@code name} in {@code section}, now dropped */
        private static boolean removed(@NonNull Map<String, Object> tree, @NonNull String section,
                                       @NonNull String name) {
            if (KEYED_SECTIONS.contains(section)) {
                if (tree.get(section) == null) {
                    return false;
                }
                Map<String, Object> entries = new LinkedHashMap<>(Tree.map(tree.get(section), section));
                boolean held = entries.remove(name) != null;
                tree.put(section, entries);
                return held;
            }
            if ("cards".equals(section)) {
                List<Object> cards = new ArrayList<>(Tree.optionalList(tree, "cards", ""));
                int at = cardIndex(cards, name);
                if (at >= 0) {
                    cards.remove(at);
                    tree.put(section, cards);
                }
                return at >= 0;
            }
            List<String> commands = new ArrayList<>(Tree.stringList(tree, "commands", ""));
            boolean held = commands.remove(name);
            tree.put(section, commands);
            return held;
        }

        private static int cardIndex(@NonNull List<Object> cards, @NonNull String title) {
            for (int index = 0; index < cards.size(); index++) {
                if (cards.get(index) instanceof Map<?, ?> card && title.equals(card.get("title"))) {
                    return index;
                }
            }
            return -1;
        }

        private @NonNull GamePackage declared(@Nullable Object parsed) {
            Map<String, Object> root = Tree.map(parsed, "");
            Tree.onlyKeys(root, "", MEMBERS.toArray(String[]::new));
            if (!(root.get("v") instanceof Number version) || version.doubleValue() != FORMAT_VERSION) {
                throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_version")
                    .withArg("version", String.valueOf(root.get("v"))).withArg("supported", FORMAT_VERSION));
            }
            String name = Tree.requiredString(root, "name", "");
            for (Map.Entry<String, Integer> most : MOST.entrySet()) {
                int count = root.get(most.getKey()) instanceof Map<?, ?> map ? map.size()
                    : root.get(most.getKey()) instanceof List<?> list ? list.size() : 0;
                if (count > most.getValue()) {
                    throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_too_many")
                        .withArg("line", lineAt(most.getKey())).withArg("section", most.getKey())
                        .withArg("count", count).withArg("limit", most.getValue()));
                }
            }
            Map<String, GamePackage.Ask> asks = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Object>> entry : section(root, "asks").entrySet()) {
                asks.put(entry.getKey(), ask(entry.getKey(), entry.getValue()));
            }
            Map<String, GamePackage.Fact> facts = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Object>> entry : section(root, "facts").entrySet()) {
                facts.put(entry.getKey(), fact(entry.getKey(), entry.getValue(), asks));
            }
            String headline = optional(root, "headline", "");
            if (headline != null && (facts.get(headline) == null || !facts.get(headline).type().counts())) {
                throw unknown("headline", headline);
            }
            Map<String, GamePackage.Action> actions = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Object>> entry : section(root, "actions").entrySet()) {
                actions.put(entry.getKey(), action(entry.getKey(), entry.getValue()));
            }
            List<GamePackage.Card> cards = new ArrayList<>();
            List<Object> cardList = Tree.optionalList(root, "cards", "");
            Set<String> titles = new HashSet<>();
            for (int index = 0; index < cardList.size(); index++) {
                GamePackage.Card card = card(Tree.index("cards", index), cardList.get(index), facts, actions);
                // A card is named by its title (a merge, a remove, a manager's arrangement): two of one title refused.
                if (!titles.add(card.title())) {
                    throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_card_twice")
                        .withArg("line", lineAt(Tree.index("cards", index))).withArg("title", card.title()));
                }
                cards.add(card);
            }
            Map<String, GamePackage.PlayerList> lists = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Object>> entry : section(root, "lists").entrySet()) {
                lists.put(entry.getKey(), list(entry.getKey(), entry.getValue(), facts, actions));
            }
            if (lists.values().stream().filter(GamePackage.PlayerList::side).count() > 1
                    || !lists.isEmpty() && lists.values().stream().allMatch(GamePackage.PlayerList::side)) {
                // One main card with its views and at most one card beside it: what the Players tab draws.
                throw shape("lists");
            }
            List<String> commands = Tree.stringList(root, "commands", "");
            for (String command : commands) {
                command(command, actions);
            }
            return new GamePackage(this.text, name, headline, asks, facts, actions, List.copyOf(cards),
                Collections.unmodifiableMap(lists), List.copyOf(commands), this.proxy(root), this.secretWays(root),
                this.files(root), this.basis, this.snapshot(root));
        }

        /**
         * @return how the package holds its server still for a snapshot, null for a package that says nothing of it
         * AIDEV-NOTE: each line is one console line, as an action's; {@code within} bounds the {@code wait} alone, and
         * a {@code wait} needs a line it waits on.
         */
        private GamePackage.@Nullable Snapshot snapshot(@NonNull Map<String, Object> root) {
            if (root.get("snapshot") == null) {
                return null;
            }
            String at = "snapshot";
            Map<String, Object> entry = Tree.map(root.get(at), at);
            Tree.onlyKeys(entry, at, "before", "after", "wait", "within");
            List<String> before = this.snapshotLines(entry, at, "before");
            List<String> after = this.snapshotLines(entry, at, "after");
            if (before.isEmpty() != after.isEmpty()) {
                // A pause resumes what it paused, and nothing resumes what was never paused.
                throw shape(Tree.child(at, before.isEmpty() ? "before" : "after"));
            }
            String waitText = optional(entry, "wait", at);
            Pattern wait = null;
            if (waitText != null) {
                if (before.isEmpty()) {
                    throw shape(Tree.child(at, "wait"));
                }
                try {
                    wait = Pattern.compile(waitText);
                } catch (PatternSyntaxException unreadable) {
                    throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_pattern")
                        .withArg("line", lineAt(Tree.child(at, "wait"))).withArg("entry", at)
                        .withArg("reason", unreadable.getDescription()));
                }
            }
            Duration within = SNAPSHOT_WAIT;
            if (entry.get("within") != null) {
                if (!(entry.get("within") instanceof Number seconds) || wait == null || seconds.longValue() < 1
                        || seconds.longValue() > MOST_SNAPSHOT_WAIT.toSeconds()) {
                    throw shape(Tree.child(at, "within"));
                }
                within = Duration.ofSeconds(seconds.longValue());
            }
            return new GamePackage.Snapshot(before, after, wait, within);
        }

        /** @return the snapshot's lines under {@code key}, each one console line; none when absent */
        private @NonNull List<String> snapshotLines(@NonNull Map<String, Object> entry, @NonNull String at,
                                                    @NonNull String key) {
            List<String> lines = entry.get(key) == null ? List.of() : Tree.stringList(entry, key, at);
            if (lines.size() > MOST_SNAPSHOT_LINES
                    || lines.stream().anyMatch(line -> !GameInputKind.TEXT.admits(line))) {
                throw shape(Tree.child(at, key));
            }
            return List.copyOf(lines);
        }

        /**
         * @return the proxy config file the package declares, null for a package of no proxy
         * AIDEV-NOTE: the file is a path inside one volume of the app, never an absolute path or one leaving it, so a
         * package can name nothing but the app's own data.
         */
        private @Nullable ProxyConfigFile proxy(@NonNull Map<String, Object> root) {
            if (root.get("proxy") == null) {
                return null;
            }
            String at = "proxy";
            Map<String, Object> entry = Tree.map(root.get(at), at);
            Tree.onlyKeys(entry, at, "volume", "file", "servers", "try", "forced_hosts", "names", "secret", "reload");
            String volume = this.volume(entry, at);
            String file = this.file(entry, at);
            Pattern names;
            try {
                names = Pattern.compile(Tree.requiredString(entry, "names", at));
            } catch (PatternSyntaxException unreadable) {
                throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_pattern")
                    .withArg("line", lineAt(Tree.child(at, "names"))).withArg("entry", at)
                    .withArg("reason", unreadable.getDescription()));
            }
            String reload = optional(entry, "reload", at);
            if (reload != null && !GameInputKind.TEXT.admits(reload)) {
                // One line, no control character: a reload is a console line like an action's.
                throw shape(Tree.child(at, "reload"));
            }
            return new ProxyConfigFile(volume, file, Tree.requiredString(entry, "servers", at),
                Tree.requiredString(entry, "try", at), Tree.requiredString(entry, "forced_hosts", at), names,
                optional(entry, "secret", at), reload);
        }

        /**
         * @return the parts of the app's config files the package declares Hohenheim's, in document order
         * AIDEV-NOTE: each in one volume of the app by a relative path, as the proxy's file, in a registered format;
         * a key is the format's own spelling (a TOML table, a dotted YAML key path).
         */
        private @NonNull List<OwnedFilePart> files(@NonNull Map<String, Object> root) {
            List<OwnedFilePart> parts = new ArrayList<>();
            List<Object> declared = Tree.optionalList(root, "files", "");
            for (int index = 0; index < declared.size(); index++) {
                String at = Tree.index("files", index);
                Map<String, Object> entry = Tree.map(declared.get(index), at);
                Tree.onlyKeys(entry, at, "volume", "file", "format", "owns", "when");
                String formatId = Tree.requiredString(entry, "format", at);
                Identifier id = Identifier.tryParse(formatId);
                FileFormat format = id == null ? null : FileFormats.REGISTRY.get(id);
                if (format == null) {
                    throw unknown(Tree.child(at, "format"), formatId);
                }
                List<String> owns = Tree.stringList(entry, "owns", at);
                if (owns.isEmpty()
                        || owns.stream().anyMatch(key -> !format.names(key) || !GameInputKind.TEXT.admits(key))) {
                    throw shape(Tree.child(at, "owns"));
                }
                OwnedFilePart part = new OwnedFilePart(this.volume(entry, at), this.file(entry, at), format, owns,
                    this.when(entry, at));
                if (parts.stream().anyMatch(other -> other.volume().equals(part.volume())
                        && other.file().equals(part.file()))) {
                    // One file, one declaration of what is Hohenheim's in it: two would leave one unsaid.
                    throw shape(Tree.child(at, "file"));
                }
                parts.add(part);
            }
            return List.copyOf(parts);
        }

        /** @return the volume an entry names: one of the app's by its name */
        private @NonNull String volume(@NonNull Map<String, Object> entry, @NonNull String at) {
            String volume = Tree.requiredString(entry, "volume", at);
            if (!VOLUME_NAME.matcher(volume).matches()) {
                throw shape(Tree.child(at, "volume"));
            }
            return volume;
        }

        /** @return the file an entry names: a path inside its volume, never absolute or leaving it */
        private @NonNull String file(@NonNull Map<String, Object> entry, @NonNull String at) {
            String file = Tree.requiredString(entry, "file", at);
            if (!insideFolder(file)) {
                throw shape(Tree.child(at, "file"));
            }
            return file;
        }

        /** @return the ways a server behind a proxy takes its secret, in document order */
        private @NonNull List<GamePackage.SecretWay> secretWays(@NonNull Map<String, Object> root) {
            List<GamePackage.SecretWay> ways = new ArrayList<>();
            List<Object> declared = Tree.optionalList(root, "proxy_secret", "");
            for (int index = 0; index < declared.size(); index++) {
                String at = Tree.index("proxy_secret", index);
                Map<String, Object> entry = Tree.map(declared.get(index), at);
                Tree.onlyKeys(entry, at, "when", "variable", "label");
                String variable = Tree.requiredString(entry, "variable", at);
                if (!variable.matches(VARIABLE_NAME)) {
                    throw shape(Tree.child(at, "variable"));
                }
                ways.add(new GamePackage.SecretWay(this.when(entry, at), variable,
                    Tree.requiredString(entry, "label", at)));
            }
            return List.copyOf(ways);
        }

        /** @return the entry's {@code "when"}: per environment name the values one of which it holds; always when absent */
        private @NonNull EnvironmentWhen when(@NonNull Map<String, Object> entry, @NonNull String at) {
            Map<String, List<String>> when = new LinkedHashMap<>();
            String whenAt = Tree.child(at, "when");
            Map<String, Object> conditions = entry.get("when") == null ? Map.of()
                : Tree.map(entry.get("when"), whenAt);
            for (String name : conditions.keySet()) {
                if (!name.matches(VARIABLE_NAME)) {
                    throw shape(whenAt);
                }
                when.put(name, List.copyOf(Tree.stringList(conditions, name, whenAt)));
            }
            return new EnvironmentWhen(when);
        }

        /**
         * Refuses a quick command Play cannot draw: an action the package does not declare, or one asking more than
         * one input, which is all a command's button carries beside it.
         */
        private void command(@NonNull String command, @NonNull Map<String, GamePackage.Action> actions) {
            GamePackage.Action declared = actions.get(command);
            if (declared == null) {
                throw unknown("commands", command);
            }
            if (declared.inputs().size() > 1) {
                throw shape(Tree.child("actions", command));
            }
        }

        private GamePackage.@NonNull Ask ask(@NonNull String name, @NonNull Map<String, Object> entry) {
            String at = Tree.child("asks", name);
            String protocolId = Tree.requiredString(entry, "protocol", at);
            Identifier id = Identifier.tryParse(protocolId);
            GameAsk protocol = id == null ? null : GameAsks.REGISTRY.get(id);
            if (protocol == null) {
                throw unknown(Tree.child(at, "protocol"), protocolId);
            }
            Set<String> allowed = new LinkedHashSet<>(List.of("protocol", "every"));
            if (protocol.onPort()) {
                allowed.add("port");
            }
            allowed.addAll(protocol.settings());
            Tree.onlyKeys(entry, at, allowed.toArray(String[]::new));
            Duration every = InstanceFigures.INTERVAL;
            if (entry.get("every") != null) {
                if (!(entry.get("every") instanceof Number seconds)
                        || seconds.longValue() < InstanceFigures.INTERVAL.toSeconds() || seconds.longValue() > 86_400) {
                    throw shape(Tree.child(at, "every"));
                }
                every = Duration.ofSeconds(seconds.longValue());
            }
            Map<String, String> settings = new LinkedHashMap<>();
            for (String setting : protocol.settings()) {
                String value = optional(entry, setting, at);
                if (value != null) {
                    // A setting that names an app variable holds its NAME: a pasted secret is refused, never kept.
                    boolean variable = protocol.variableSettings().contains(setting);
                    if (variable ? !value.matches(VARIABLE_NAME) : !protocol.admits(setting, value)) {
                        throw shape(Tree.child(at, setting));
                    }
                    settings.put(setting, value);
                }
            }
            return new GamePackage.Ask(name, protocol, protocol.onPort() ? Tree.requiredString(entry, "port", at)
                : null, every, Map.copyOf(settings));
        }

        private GamePackage.@NonNull Fact fact(@NonNull String name, @NonNull Map<String, Object> entry,
                                               @NonNull Map<String, GamePackage.Ask> asks) {
            String at = Tree.child("facts", name);
            Tree.onlyKeys(entry, at, "type", "label", "ask", "read", "maximum", "send", "pattern", "each");
            String typeId = Tree.requiredString(entry, "type", at);
            Identifier id = Identifier.tryParse(typeId);
            GameFactType type = id == null ? null : GameFactTypes.REGISTRY.get(id);
            if (type == null) {
                throw unknown(Tree.child(at, "type"), typeId);
            }
            String askName = Tree.requiredString(entry, "ask", at);
            GamePackage.Ask ask = asks.get(askName);
            if (ask == null) {
                throw unknown(Tree.child(at, "ask"), askName);
            }
            String read = optional(entry, "read", at);
            String maximum = optional(entry, "maximum", at);
            String send = optional(entry, "send", at);
            String patternText = optional(entry, "pattern", at);
            if (ask.protocol().asksLines() ? send == null || read != null : read == null || send != null
                    || patternText != null) {
                throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_missing").withArg("line", lineAt(at))
                    .withArg("entry", at).withArg("what", ask.protocol().asksLines() ? "send" : "read"));
            }
            if (ask.protocol().needsPattern() && patternText == null) {
                // The answer is read among everything else the server says: only a pattern tells it apart.
                throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_missing").withArg("line", lineAt(at))
                    .withArg("entry", at).withArg("what", "pattern"));
            }
            if (maximum != null && (!type.counts() || ask.protocol().asksLines())) {
                throw shape(Tree.child(at, "maximum"));
            }
            if (send != null && (!GameInputKind.TEXT.admits(send) || !ask.protocol().admitsLine(send))) {
                // One line, no control character: a package never sends a second line where it asks one. A line
                // its protocol reads as more than a line (a file's path) is judged by it too.
                throw shape(Tree.child(at, "send"));
            }
            Pattern pattern = null;
            if (patternText != null) {
                try {
                    pattern = Pattern.compile(patternText);
                } catch (PatternSyntaxException unreadable) {
                    throw refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_pattern")
                        .withArg("line", lineAt(Tree.child(at, "pattern"))).withArg("entry", at)
                        .withArg("reason", unreadable.getDescription()));
                }
            }
            boolean each = Tree.optionalBoolean(entry, "each", false, at);
            if (each && (pattern == null || !type.readsEach())) {
                // Every match is one entry: only a type read entry by entry (names, a time per player) lists so.
                throw shape(Tree.child(at, "each"));
            }
            return new GamePackage.Fact(name, type, Tree.requiredString(entry, "label", at), askName, read, maximum,
                send, pattern, each);
        }

        private GamePackage.@NonNull PlayerList list(@NonNull String name, @NonNull Map<String, Object> entry,
                                                     @NonNull Map<String, GamePackage.Fact> facts,
                                                     @NonNull Map<String, GamePackage.Action> actions) {
            String at = Tree.child("lists", name);
            Tree.onlyKeys(entry, at, "label", "fact", "actions", "add", "side", "columns", "switch");
            String fact = Tree.requiredString(entry, "fact", at);
            if (facts.get(fact) == null || !facts.get(fact).type().listsPlayers()) {
                throw unknown(Tree.child(at, "fact"), fact);
            }
            List<String> offered = Tree.stringList(entry, "actions", at);
            for (String action : offered) {
                playerAction(Tree.child(at, "actions"), action, actions);
            }
            String add = optional(entry, "add", at);
            if (add != null) {
                playerAction(at, add, actions);
            }
            List<String> columns = entry.get("columns") == null ? List.of() : Tree.stringList(entry, "columns", at);
            Set<GameFactType> drawn = new HashSet<>();
            for (String column : columns) {
                GamePackage.Fact shown = facts.get(column);
                if (shown == null || shown.type().playerColumn() == null) {
                    throw unknown(Tree.child(at, "columns"), column);
                }
                if (!drawn.add(shown.type())) {
                    // A row draws one column per kind of fact: a second of the same kind would stand in its place.
                    throw shape(Tree.child(at, "columns"));
                }
            }
            return new GamePackage.PlayerList(name, Tree.requiredString(entry, "label", at), fact,
                List.copyOf(offered), add, Tree.optionalBoolean(entry, "side", false, at), List.copyOf(columns),
                this.listSwitch(at, entry, facts, actions));
        }

        /**
         * @return the list's switch: a switch fact it stands as and the actions turning it on and off, each asking
         *         nothing (an optional input aside), so a press sends it as it is; null for a list with none
         */
        private GamePackage.@Nullable ListSwitch listSwitch(@NonNull String listAt, @NonNull Map<String, Object> entry,
                                                            @NonNull Map<String, GamePackage.Fact> facts,
                                                            @NonNull Map<String, GamePackage.Action> actions) {
            if (entry.get("switch") == null) {
                return null;
            }
            String at = Tree.child(listAt, "switch");
            Map<String, Object> declared = Tree.map(entry.get("switch"), at);
            Tree.onlyKeys(declared, at, "fact", "on", "off");
            String fact = Tree.requiredString(declared, "fact", at);
            if (facts.get(fact) == null || !facts.get(fact).type().switches()) {
                throw unknown(Tree.child(at, "fact"), fact);
            }
            String on = Tree.requiredString(declared, "on", at);
            String off = Tree.requiredString(declared, "off", at);
            for (String action : List.of(on, off)) {
                GamePackage.Action sent = actions.get(action);
                if (sent == null) {
                    throw unknown(at, action);
                }
                if (sent.inputs().values().stream().anyMatch(input -> !input.optional())) {
                    throw shape(Tree.child("actions", action));
                }
            }
            if (on.equals(off)) {
                throw shape(at);
            }
            return new GamePackage.ListSwitch(fact, on, off);
        }

        /**
         * Refuses an action a player's menu or a list's own field cannot send: one the package does not declare, or
         * one asking anything but a player (an optional input aside), which is all a menu or that field fills.
         */
        private void playerAction(@NonNull String at, @NonNull String action,
                                  @NonNull Map<String, GamePackage.Action> actions) {
            GamePackage.Action declared = actions.get(action);
            if (declared == null) {
                throw unknown(at, action);
            }
            if (!declared.inputs().containsKey(GameInputKind.PLAYER) || declared.inputs().entrySet().stream()
                    .anyMatch(input -> input.getKey() != GameInputKind.PLAYER && !input.getValue().optional())) {
                throw hole(Tree.child(at, action), GameInputKind.PLAYER.token());
            }
        }

        private GamePackage.@NonNull Action action(@NonNull String name, @NonNull Map<String, Object> entry) {
            String at = Tree.child("actions", name);
            Tree.onlyKeys(entry, at, "label", "send", "inputs", "right", "confirm");
            String send = Tree.requiredString(entry, "send", at);
            if (!GameInputKind.TEXT.admits(send)) {
                throw shape(Tree.child(at, "send"));
            }
            Map<GameInputKind, GamePackage.Input> inputs = new EnumMap<>(GameInputKind.class);
            String inputsAt = Tree.child(at, "inputs");
            Map<String, Object> declared = entry.get("inputs") == null ? Map.of() : Tree.map(entry.get("inputs"),
                inputsAt);
            for (Map.Entry<String, Object> input : declared.entrySet()) {
                String inputAt = Tree.child(inputsAt, input.getKey());
                GameInputKind kind = GameInputKind.forToken(input.getKey());
                if (kind == null) {
                    throw unknown(inputAt, input.getKey());
                }
                Map<String, Object> spec = Tree.map(input.getValue(), inputAt);
                Tree.onlyKeys(spec, inputAt, "label", "optional");
                String label = optional(spec, "label", inputAt);
                inputs.put(kind, new GamePackage.Input(label == null ? input.getKey() : label,
                    Tree.optionalBoolean(spec, "optional", false, inputAt)));
            }
            Set<String> holes = new LinkedHashSet<>();
            Matcher matcher = HOLE.matcher(send);
            while (matcher.find()) {
                holes.add(matcher.group(1));
            }
            for (String hole : holes) {
                GameInputKind kind = GameInputKind.forToken(hole);
                if (kind == null || !inputs.containsKey(kind)) {
                    throw hole(at, hole);
                }
            }
            for (GameInputKind kind : inputs.keySet()) {
                if (!holes.contains(kind.token())) {
                    throw hole(at, kind.token());
                }
            }
            // AIDEV-NOTE: an action is a console line, so the console right is the one it can be offered under; a
            // package naming another is refused until a channel answering to that right exists.
            String right = optional(entry, "right", at);
            if (right != null && !HohenheimCapabilities.CONSOLE.equals(right)) {
                throw unknown(Tree.child(at, "right"), right);
            }
            return new GamePackage.Action(name, Tree.requiredString(entry, "label", at), send,
                Collections.unmodifiableMap(inputs), HohenheimCapabilities.CONSOLE,
                Tree.optionalBoolean(entry, "confirm", false, at));
        }

        private GamePackage.@NonNull Card card(@NonNull String at, @Nullable Object raw,
                                               @NonNull Map<String, GamePackage.Fact> facts,
                                               @NonNull Map<String, GamePackage.Action> actions) {
            Map<String, Object> entry = Tree.map(raw, at);
            Tree.onlyKeys(entry, at, "widget", "title", "facts", "actions");
            String widgetId = Tree.requiredString(entry, "widget", at);
            Identifier widget = Identifier.tryParse(widgetId);
            if (widget == null || !HohenheimWidgets.GAME_CARDS.contains(widget)) {
                throw unknown(Tree.child(at, "widget"), widgetId);
            }
            List<String> shown = Tree.stringList(entry, "facts", at);
            for (String fact : shown) {
                if (!facts.containsKey(fact)) {
                    throw unknown(Tree.child(at, "facts"), fact);
                }
                if (!facts.get(fact).type().drawnOnCards()) {
                    // A switch or a time per player is drawn by a list, never as a line of a card.
                    throw shape(Tree.child(at, "facts"));
                }
            }
            List<String> offered = Tree.stringList(entry, "actions", at);
            for (String action : offered) {
                // A card offers an action in each player's menu, which fills the player and nothing else.
                playerAction(Tree.child(at, "actions"), action, actions);
            }
            return new GamePackage.Card(widget, Tree.requiredString(entry, "title", at), List.copyOf(shown),
                List.copyOf(offered));
        }

        /** @return the section's entries by name, each a map; an absent section is empty */
        private @NonNull Map<String, Map<String, Object>> section(@NonNull Map<String, Object> root,
                                                                  @NonNull String key) {
            if (root.get(key) == null) {
                return Map.of();
            }
            Map<String, Map<String, Object>> typed = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : Tree.map(root.get(key), key).entrySet()) {
                String at = Tree.child(key, entry.getKey());
                if (!entry.getKey().matches("[a-z][a-z0-9_]{0,47}")) {
                    throw shape(at);
                }
                typed.put(entry.getKey(), Tree.map(entry.getValue(), at));
            }
            return typed;
        }

        /** @return the optional non-blank string member {@code key}, null when absent */
        private static @Nullable String optional(@NonNull Map<String, Object> entry, @NonNull String key,
                                                 @NonNull String at) {
            Object raw = entry.get(key);
            return raw == null ? null : Tree.nonBlank(raw, Tree.child(at, key));
        }

        /**
         * @param path a {@link Tree} path: {@code section.entry.member}, {@code cards[i].member}, or a root member
         * @return the line that path's entry, or its member when found after the entry, stands on; 1 for the root
         */
        private int lineAt(@NonNull String path) {
            if (path.isEmpty()) {
                return 1;
            }
            Matcher card = CARD_PATH.matcher(path);
            if (card.lookingAt()) {
                int line = lineOfCard(Integer.parseInt(card.group(1)));
                return card.group(2) == null ? line : lineAfter(line, card.group(2));
            }
            String[] steps = path.replaceAll("\\[\\d+]", "").split("\\.");
            if (steps.length == 1) {
                return lineOf(steps[0]);
            }
            int entryLine = lineOf(steps[0], steps[1]);
            return steps.length == 2 ? entryLine : lineAfter(entryLine, steps[2]);
        }

        /** @return the line of the first {@code "keys[i]"} after the previous one, the last found when one is not */
        private int lineOf(@NonNull String... keys) {
            int offset = 0;
            int line = 1;
            for (String key : keys) {
                int at = this.text.indexOf('"' + key + '"', offset);
                if (at < 0) {
                    return line;
                }
                offset = at + key.length() + 2;
                line = lineNumber(at);
            }
            return line;
        }

        private int lineOfCard(int index) {
            int at = this.text.indexOf("\"cards\"");
            if (at < 0) {
                return 1;
            }
            int seen = -1;
            int depth = 0;
            for (int i = this.text.indexOf('[', at) + 1; i > 0 && i < this.text.length(); i++) {
                char c = this.text.charAt(i);
                if (c == '{') {
                    if (depth == 0 && ++seen == index) {
                        return lineNumber(i);
                    }
                    depth++;
                } else if (c == '}') {
                    depth--;
                }
            }
            return lineNumber(at);
        }

        /** @return the line of the first {@code "key"} at or after {@code line}, {@code line} when none follows */
        private int lineAfter(int line, @NonNull String key) {
            int offset = 0;
            for (int seen = 1; seen < line && offset >= 0; seen++) {
                offset = this.text.indexOf('\n', offset) + 1;
            }
            int at = this.text.indexOf('"' + key + '"', Math.max(0, offset));
            return at < 0 ? line : lineNumber(at);
        }

        private int lineNumber(int offset) {
            int line = 1;
            for (int i = 0; i < offset && i < this.text.length(); i++) {
                if (this.text.charAt(i) == '\n') {
                    line++;
                }
            }
            return line;
        }

        private @NonNull Refused shape(@NonNull String entry) {
            return refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_shape").withArg("line", lineAt(entry))
                .withArg("entry", entry));
        }

        private @NonNull Refused unknown(@NonNull String entry, @NonNull String name) {
            return refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_unknown").withArg("line", lineAt(entry))
                .withArg("entry", entry).withArg("name", name));
        }

        private @NonNull Refused hole(@NonNull String entry, @NonNull String hole) {
            return refused(HohenheimMicrocopy.VIOLATIONS.of("game_package_hole").withArg("line", lineAt(entry))
                .withArg("entry", entry).withArg("hole", hole));
        }

        private static @NonNull Refused refused(@NonNull Microcopy words) {
            return new Refused(words);
        }
    }
}
