package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.host.SshKeyLine;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.host.HeldSetting;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.SshKeys;
import be.elevenways.hohenheim.server.security.SshSignIns;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.resource.RecordTab;

import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.peer.CarriedReads;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * A server's SSH keys (board FO307 screen 5): which key opens which account, whose it is, since when, when it was last
 * used and from where, from what is stored (SshKeys, SshSignIns). A managed server's are read there, and named there.
 *
 * AIDEV-NOTE: what is not known is said in its place and never left blank or shown as "never". A linked server kept to
 * chosen people is named to nobody else, a key's own words included ({@link ServerSight#wordsTold}). Localized content:
 * none, a key's name and comment are its people's words.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerSshKeysTab implements RecordTab.Rendered<Row> {

    private static final Identifier READ = HohenheimIds.id("server_ssh_keys");

    /** The read line of a server's keys. */
    static final String READ_KEYS = "ssh_keys";

    private static final int SHORT = 15;

    private static final PanelAction<Row> NAME = PanelAction.<Row, Microcopy>places(SystemOperations.NAME_SSH_KEY,
            ActionPlacement.ROW, (request, told) -> CmsActionResult.refreshWithToast(told))
        .perItem(SystemOperations.SSH_KEY.getName())
        .label(words("name_it"))
        .style(ActionStyle.OUTLINE)
        .confirmation(ConfirmationSpec.builder().title(words("name_it")).body(words("name_help"))
            .confirmLabel(words("name_save")).build())
        .build();

    /** Declares the read a master draws a managed server's tab from; called at the MODULES boot stage. */
    public static void init() {
        CarriedReads.declare(READ, HostModel.class, (server, asked, after, limit, person) -> {
            if (!person.hasPermission(HohenheimSources.ADMIN_ACCESS)) {
                throw new DomainRefusal(ZenitRefusalReason.PERMISSION_DENIED, "Not permitted");
            }
            List<Map<String, Object>> rows = rowsOf(server);
            return new CarriedReads.Page(rows.subList(0, Math.min(rows.size(), limit)), null);
        });
    }

    static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.SERVER_SSH_KEYS.of(key);
    }

    @Override public @NonNull Identifier id() { return READ; }
    @Override public @NonNull Microcopy label() { return words("tab"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.SSH_KEYS; }
    @Override public @NonNull Icon icon() { return Icon.of("key"); }
    @Override public boolean servesHeld() { return true; }
    @Override public @NonNull List<PanelAction<Row>> actions() { return List.of(NAME); }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row server) {
        AccessContext access = request.access();
        UnaryOperator<Microcopy> told = ServerSight.wordsTold(access);
        List<Map<String, Object>> rows = List.of();
        String trouble = null;
        try {
            rows = server instanceof KeptRow held
                ? CarriedReads.page(READ, held, Map.of(), null, CarriedReads.MOST, access).rows() : rowsOf(server);
        } catch (DomainRefusal | Violations silent) {
            trouble = access.text(SystemTab.words("why_no_answer"));
        }
        Map<String, Object> state = rows.isEmpty() ? Map.of() : rows.getFirst();
        Instant read = HeldSetting.instant(state.get("read"));
        Instant since = HeldSetting.instant(state.get("since"));
        if (trouble == null && state.get("trouble") instanceof String said) {
            trouble = access.text((read == null ? words("silent_never") : words("silent_since").withArg("at", read))
                .withArg("words", said));
        }
        String page = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, SystemTab.keyOf(server),
            this.slug()).toUrl();
        List<SshKeyLine> lines = new ArrayList<>();
        for (Map<String, Object> key : rows.isEmpty() ? rows : rows.subList(1, rows.size())) {
            String whole = RawValues.trimmed(key.get("key"));
            InvokeActionState offered = CmsSupport.tabAction(request, NAME, HohenheimSlugs.HOSTS, server, this.slug(),
                whole, page);
            lines.add(new SshKeyLine(access.text(told.apply(nameWords(key))), whole.length() > SHORT
                ? whole.substring(0, SHORT) : whole, whole, Boolean.TRUE.equals(key.get("limited"))
                ? access.text(words("limited")) : null, RawValues.trimmed(key.get("account")),
                access.text(addedWords(key)), access.text(usedWords(key, since)),
                access.text(told.apply(fromWords(key))), access.text(countWords(key, since)),
                offered == null || !(key.get("name") instanceof String) ? offered
                    : offered.withLabel(words("name_change"))));
        }
        List<String> notes = new ArrayList<>();
        for (Microcopy note : notes(state, since)) {
            notes.add(access.text(note));
        }
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(request.conduit(), HohenheimMicrocopy.SERVER_SSH_KEYS,
            SystemTab.nameOf(server)));
        vars.put("head", recordHead(request.conduit()));
        vars.put("lead", access.text(read == null ? words("lead_unread") : words("lead").withArg("at", read)));
        vars.put("notes", notes);
        vars.put("trouble", trouble);
        vars.put("empty", lines.isEmpty() ? access.text(words(read == null ? "none_known" : "none")) : null);
        vars.put("keys", lines);
        return new RenderTemplateResult(HohenheimTemplateIds.SERVER_SSH_KEYS, vars);
    }

    // -- what is told of a server, by itself --------------------------------------------------------------------------

    /** The first row is of the server, each after it one key at one account, the last used first. */
    private static @NonNull List<Map<String, Object>> rowsOf(@NonNull Row server) {
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        return rowsThrough(through == null ? server : through);
    }

    private static @NonNull List<Map<String, Object>> rowsThrough(@NonNull Row through) {
        SshKeys.State state = SshKeys.stateOf(through);
        SshSignIns.Memory memory = SshSignIns.memoryOf(through);
        Map<String, Object> told = new LinkedHashMap<>();
        told.put("read", text(state == null ? null : state.readAt()));
        told.put("trouble", state == null ? null : state.trouble());
        told.put("since", text(memory == null ? null : memory.since()));
        told.put("also", state == null ? "" : String.join(",", state.also()));
        told.put("unread", state == null ? "" : String.join(", ", state.unread()));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (SshKeys.Key key : state == null ? List.<SshKeys.Key>of() : state.keys()) {
            SshSignIns.Use use = memory == null ? null : memory.of(key.account(), key.fingerprint());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", key.fingerprint());
            row.put("account", key.account());
            row.put("limited", key.limited());
            row.put("comment", key.comment());
            row.put("name", SshKeys.nameOf(through, key.fingerprint()));
            row.put("added", text(key.added()));
            row.put("seen", text(key.seen()));
            row.put("used", text(use == null ? null : use.last()));
            row.put("count", use == null ? 0 : use.lately());
            row.put("from", use == null ? "" : String.join(", ", use.from().keySet().stream().map(address -> {
                String named = SshSignIns.nameAt(address);
                return named == null ? address : named;
            }).distinct().toList()));
            rows.add(row);
        }
        rows.sort(Comparator.comparing((Map<String, Object> row) -> String.valueOf(row.get("used")).startsWith("2")
            ? String.valueOf(row.get("used")) : "").reversed());
        rows.addFirst(told);
        return rows;
    }

    private static @Nullable String text(@Nullable Instant at) {
        return at == null ? null : at.toString();
    }

    // -- in words -----------------------------------------------------------------------------------------------------

    private static @NonNull Microcopy nameWords(@NonNull Map<String, Object> key) {
        String comment = RawValues.trimmed(key.get("comment"));
        return key.get("name") instanceof String name ? Microcopy.literal(name)
            : comment.isEmpty() ? words("no_name") : words("no_name_comment").withArg("comment", comment);
    }

    private static @NonNull Microcopy addedWords(@NonNull Map<String, Object> key) {
        Instant added = HeldSetting.instant(key.get("added"));
        Instant seen = HeldSetting.instant(key.get("seen"));
        return added != null ? words("added_at").withArg("at", added)
            : seen != null ? words("added_before").withArg("at", seen) : words("not_known");
    }

    private static @NonNull Microcopy usedWords(@NonNull Map<String, Object> key, @Nullable Instant since) {
        Instant used = HeldSetting.instant(key.get("used"));
        return used != null ? words("used_at").withArg("at", used)
            : since != null ? words("used_not_since").withArg("since", since) : words("not_known");
    }

    private static @NonNull Microcopy fromWords(@NonNull Map<String, Object> key) {
        String from = RawValues.trimmed(key.get("from"));
        return from.isEmpty() ? words("not_known") : Microcopy.literal(from);
    }

    private static @NonNull Microcopy countWords(@NonNull Map<String, Object> key, @Nullable Instant since) {
        return since == null ? words("not_known")
            : words("counted").withArg("count", RawValues.intOr(key.get("count"), 0));
    }

    private static @NonNull List<Microcopy> notes(@NonNull Map<String, Object> state, @Nullable Instant since) {
        List<Microcopy> notes = new ArrayList<>();
        if (state.isEmpty()) {
            return notes;
        }
        notes.add(since == null ? words("uses_unread") : words("uses_since").withArg("since", since));
        for (String also : RawValues.trimmed(state.get("also")).split(",")) {
            if ("command".equals(also) || "certificates".equals(also)) {
                notes.add(words("also_" + also));
            }
        }
        String unread = RawValues.trimmed(state.get("unread"));
        if (!unread.isEmpty()) {
            notes.add(words("unread").withArg("accounts", unread));
        }
        return notes;
    }

    /** The read lines of servers' keys: one for each key at an account, and one where none were read. */
    static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                      @NonNull AccessContext access) {
        UnaryOperator<Microcopy> told = ServerSight.wordsTold(access);
        return ServerMachines.readLines(keys, (server, all, controllerId) -> {
            Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server, all));
            if (through == null || SshKeys.stateOf(through) == null) {
                return List.of();
            }
            List<Map<String, Object>> rows = rowsThrough(through);
            Instant since = HeldSetting.instant(rows.getFirst().get("since"));
            List<RecordReadLines.Line> lines = new ArrayList<>();
            for (Map<String, Object> key : rows.subList(1, rows.size())) {
                lines.addAll(ServerMachines.line(READ_KEYS, access, told.apply(words("read_line")
                    .withArg("key", String.valueOf(key.get("key"))).withArg("account", String.valueOf(key.get("account")))
                    .withArg("name", nameWords(key)).withArg("added", addedWords(key))
                    .withArg("used", usedWords(key, since)).withArg("from", fromWords(key))
                    .withArg("count", countWords(key, since)))));
            }
            return lines;
        });
    }
}
