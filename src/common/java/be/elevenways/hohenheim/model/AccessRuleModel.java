package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.net.IpRanges;
import be.elevenways.zenit.common.orm.behaviour.TreeBehaviour;
import be.elevenways.zenit.common.orm.behaviour.TreeDeletePolicy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One node of an access list's rule TREE: either a nested any/all group or a leaf that
 * answers a single question about the request.
 *
 * AIDEV-NOTE: which fields a node carries FOLLOWS FROM ITS TYPE, declared once on the
 * {@link #TYPE} enum values, and lives in the {@link #DATA} column ({@code schemaFrom} --
 * the {@link DnsRecordModel} shape). There are deliberately NO flat username/network
 * columns: a type-specific field goes into that type's sub-schema, never into a column
 * every other type must carry. The access list itself is the implicit ROOT group, and its
 * {@code satisfy} column is that root's mode -- there is no root row.
 *
 * A leaf is created DISABLED and cannot be enabled until its data is COMPLETE (see the
 * hook below): the tree is enforced per REQUEST, so a half-typed rule that counted as a
 * FAIL would lock live traffic out of the site between two clicks. An empty draft is
 * therefore saveable, but a value that is present and nonsense never is.
 */
public class AccessRuleModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("access_rule");
    /** The access rule model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<AccessRuleModel> REF = ModelRef.of(AccessRuleModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code an access rule is named by in an assistant's tools: "RU12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "RU"));

    /** A nested group of rules, combined by its own satisfy mode. */
    public static final String TYPE_GROUP = "group";

    /** HTTP basic credentials; passes when the request presents exactly this pair. */
    public static final String TYPE_BASIC_AUTH = "basic_auth";

    /** Passes when the client address is inside the network. */
    public static final String TYPE_IP_ALLOW = "ip_allow";

    /** Passes when the client address is OUTSIDE the network. */
    public static final String TYPE_IP_DENY = "ip_deny";

    /** Passes when the request is authenticated by the named site auth provider. */
    public static final String TYPE_AUTH_PROVIDER = "auth_provider";

    /**
     * Passes when the request's address carries an unexpired signature made with one of the rule's secrets; the
     * secrets are made by Hohenheim, never typed (SignedLinkSecrets).
     */
    public static final String TYPE_SIGNED_LINK = "signed_link";

    /** PermissionSuggestionSources key: the realm of the provider THIS rule points at. */
    public static final Identifier RULE_PROVIDER_SUGGESTION_SOURCE = HohenheimIds.id("access_rule_realm");

    // --- Per-type sub-schemas (the ONLY home for type-specific fields) ---

    public static final Schema GROUP_DATA_SCHEMA = new Schema();
    public static final EnumField GROUP_SATISFY = GROUP_DATA_SCHEMA.addField(EnumField.builder("satisfy")
        .value(AccessListModel.SATISFY_ANY, v -> v.displayName("Any")
            .label(HohenheimMicrocopy.ACCESS_SATISFY.of("any"))
            .icon("check").color(ColorHue.BLUE))
        .value(AccessListModel.SATISFY_ALL, v -> v.displayName("All")
            .label(HohenheimMicrocopy.ACCESS_SATISFY.of("all"))
            .icon("list-check").color(ColorHue.ORANGE))
        .defaultValue(AccessListModel.SATISFY_ANY)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("satisfy"))
        .help(HohenheimMicrocopy.HELP.of("rule_satisfy"))
        .build());

    public static final Schema BASIC_AUTH_DATA_SCHEMA = new Schema();
    public static final StringField BASIC_AUTH_USERNAME = BASIC_AUTH_DATA_SCHEMA.addField(
        StringField.builder().name("username")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("basic_auth_user"))
            .help(HohenheimMicrocopy.HELP.of("basic_auth_user")).build());
    /** Typed in plaintext, STORED as an argon2 hash (the resource hashes on save). */
    public static final StringField BASIC_AUTH_PASSWORD = BASIC_AUTH_DATA_SCHEMA.addField(
        StringField.builder().name("password").secret()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("basic_auth_password"))
            .help(HohenheimMicrocopy.HELP.of("basic_auth_password")).build());

    /**
     * Shared by both address leaves: allow and deny ask the same question of the same
     * value and differ only in which answer passes, so they share one sub-schema.
     */
    public static final Schema NETWORK_DATA_SCHEMA = new Schema();
    public static final StringField NETWORK = NETWORK_DATA_SCHEMA.addField(
        StringField.builder().name("network")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_network"))
            .help(HohenheimMicrocopy.HELP.of("rule_network")).build());

    public static final Schema AUTH_PROVIDER_DATA_SCHEMA = new Schema();
    public static final IntegerField PROVIDER_ID = AUTH_PROVIDER_DATA_SCHEMA.addField(
        IntegerField.builder().name("provider_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_provider"))
            .help(HohenheimMicrocopy.HELP.of("rule_provider")).build());
    /**
     * Narrows the identity this leaf accepts; blank = any identity the provider
     * authenticates. Suggestions come from the CHOSEN provider's realm.
     */
    public static final StringField PROVIDER_REQUIRED_PERMISSION = AUTH_PROVIDER_DATA_SCHEMA.addField(
        PermissionField.builder("required_permission")
            .suggestionSource(RULE_PROVIDER_SUGGESTION_SOURCE)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("required_permission"))
            .help(HohenheimMicrocopy.HELP.of("required_permission")).build());
    public static final BelongsTo<SiteAuthProviderModel> PROVIDER = AUTH_PROVIDER_DATA_SCHEMA.addRelation(
        BelongsTo.to(SiteAuthProviderModel.class)
            .name("provider")
            .localKey(PROVIDER_ID)
            .remoteKey(SiteAuthProviderModel.ID)
            .build());

    /**
     * A signed link's secrets: the one in force and, after a replacement, the old one until its end.
     *
     * AIDEV-NOTE: every field is secret and drawn on the detail view only, so neither the rule editor nor a form ever
     * offers or echoes one, history redacts them and an edit keeps them; only the two secrets are encrypted, their
     * dates and makers are bookkeeping. Times are ISO instants and a maker is an account id, as text: the shape the
     * one reader (SignedLinkKeys) and the one writer (SignedLinkSecrets) agree on.
     */
    public static final Schema SIGNED_LINK_DATA_SCHEMA = new Schema();
    public static final StringField SIGNED_LINK_SECRET = SIGNED_LINK_DATA_SCHEMA.addField(
        StringField.builder().name("secret").secret().encrypted().visibleIn(EditView.DETAIL)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_signed_link_secret"))
            .help(HohenheimMicrocopy.HELP.of("rule_signed_link_secret_help")).build());
    public static final StringField SIGNED_LINK_MADE_AT = SIGNED_LINK_DATA_SCHEMA.addField(
        StringField.builder().name("secret_made_at").secret().visibleIn(EditView.DETAIL)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_signed_link_made_at"))
            .help(HohenheimMicrocopy.HELP.of("rule_signed_link_made_at_help")).build());
    public static final StringField SIGNED_LINK_MADE_BY = SIGNED_LINK_DATA_SCHEMA.addField(
        StringField.builder().name("secret_made_by").secret().visibleIn(EditView.DETAIL)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_signed_link_made_by"))
            .help(HohenheimMicrocopy.HELP.of("rule_signed_link_made_by_help")).build());
    public static final StringField SIGNED_LINK_OLD_SECRET = SIGNED_LINK_DATA_SCHEMA.addField(
        StringField.builder().name("old_secret").secret().encrypted().visibleIn(EditView.DETAIL)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_signed_link_old_secret"))
            .help(HohenheimMicrocopy.HELP.of("rule_signed_link_old_secret_help")).build());
    public static final StringField SIGNED_LINK_OLD_MADE_AT = SIGNED_LINK_DATA_SCHEMA.addField(
        StringField.builder().name("old_secret_made_at").secret().visibleIn(EditView.DETAIL)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_signed_link_old_made_at"))
            .help(HohenheimMicrocopy.HELP.of("rule_signed_link_old_made_at_help")).build());
    public static final StringField SIGNED_LINK_OLD_MADE_BY = SIGNED_LINK_DATA_SCHEMA.addField(
        StringField.builder().name("old_secret_made_by").secret().visibleIn(EditView.DETAIL)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_signed_link_old_made_by"))
            .help(HohenheimMicrocopy.HELP.of("rule_signed_link_old_made_by_help")).build());
    public static final StringField SIGNED_LINK_OLD_UNTIL = SIGNED_LINK_DATA_SCHEMA.addField(
        StringField.builder().name("old_secret_until").secret().visibleIn(EditView.DETAIL)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_signed_link_old_until"))
            .help(HohenheimMicrocopy.HELP.of("rule_signed_link_old_until_help")).build());

    // --- Columns ---

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final IntegerField ACCESS_LIST_ID = SCHEMA.addField(
        IntegerField.builder().name("access_list_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_access_list")).build());
    /** The enclosing group row, or null for a direct child of the list's implicit root. */
    public static final IntegerField PARENT_ID = SCHEMA.addField(
        IntegerField.builder().name("parent_id").filterable(false).build());
    /**
     * The rule's position among its own siblings, dense from 0; null on a rule not placed yet, which the tree appends
     * after its siblings. Written by {@link #TREE} only.
     */
    public static final IntegerField SORT = SCHEMA.addField(
        IntegerField.builder().name("sort").build());
    /** The rule's kind: its editor offers no clear, and the save hook below refuses an empty or unknown one. */
    public static final EnumField TYPE = SCHEMA.addField(EnumField.builder("type")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_type")).help(HohenheimMicrocopy.HELP.of("rule_type"))
        .keepsAValue()
        .value(TYPE_GROUP, v -> v.displayName("Group")
            .label(HohenheimMicrocopy.ACCESS_RULE_TYPE.of("group"))
            .icon("layer-group").color(ColorHue.GRAY).schema(GROUP_DATA_SCHEMA))
        .value(TYPE_BASIC_AUTH, v -> v.displayName("Basic auth")
            .label(HohenheimMicrocopy.ACCESS_RULE_TYPE.of("basic_auth"))
            .icon("lock").color(ColorHue.AMBER).schema(BASIC_AUTH_DATA_SCHEMA))
        .value(TYPE_IP_ALLOW, v -> v.displayName("Allowed network")
            .label(HohenheimMicrocopy.ACCESS_RULE_TYPE.of("ip_allow"))
            .icon("check").color(ColorHue.GREEN).schema(NETWORK_DATA_SCHEMA))
        .value(TYPE_IP_DENY, v -> v.displayName("Denied network")
            .label(HohenheimMicrocopy.ACCESS_RULE_TYPE.of("ip_deny"))
            .icon("ban").color(ColorHue.RED).schema(NETWORK_DATA_SCHEMA))
        .value(TYPE_AUTH_PROVIDER, v -> v.displayName("Auth provider")
            .label(HohenheimMicrocopy.ACCESS_RULE_TYPE.of("auth_provider"))
            .icon("shield-halved").color(ColorHue.INDIGO).schema(AUTH_PROVIDER_DATA_SCHEMA))
        .value(TYPE_SIGNED_LINK, v -> v.displayName("Signed link")
            .label(HohenheimMicrocopy.ACCESS_RULE_TYPE.of("signed_link"))
            .icon("link").color(ColorHue.TEAL).schema(SIGNED_LINK_DATA_SCHEMA))
        .build());

    /** Type-specific configuration, shaped by the sub-schema the rule's TYPE declares. */
    public static final SchemaField DATA = SCHEMA.addField(SchemaField.builder("data")
        .schemaFrom("type")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_data")).build());

    /**
     * A DERIVED search index: the rule's own data values as one plain string.
     *
     * AIDEV-NOTE: "which access list holds 10.0.0.5" used to be answerable because the
     * addresses were a column on the list. They are per-type JSON now, which no backend
     * searches portably, so the hook below re-derives this on EVERY save -- one writer, no
     * drift, and never a label (the rendered summary is localized microcopy, this is data).
     */
    public static final StringField SEARCH_TEXT = SCHEMA.addField(
        StringField.builder().name("search_text")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_search_text")).build());

    public static final BooleanField ENABLED = SCHEMA.addField(BooleanField.builder("enabled")
        .defaultValue(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("rule_enabled"))
        .help(HohenheimMicrocopy.HELP.of("rule_enabled")).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    public static final BelongsTo<AccessListModel> ACCESS_LIST = SCHEMA.addRelation(
        BelongsTo.to(AccessListModel.class)
            .name("access_list")
            .localKey(ACCESS_LIST_ID)
            .remoteKey(AccessListModel.ID)
            .build());

    /**
     * THE rule tree: one forest per access list (the list is the scope), dense sibling positions, a cycle guard, and a
     * delete that takes the subtree with it -- an orphaned rule is a policy the proxy cannot reconstruct, and
     * AccessRuleTree refuses (denies) a list that carries one.
     */
    public static final TreeBehaviour TREE = SCHEMA.addBehaviour(TreeBehaviour.builder(PARENT_ID)
        .position(SORT)
        .scope(ACCESS_LIST_ID)
        .onDelete(TreeDeletePolicy.CASCADE)
        .build());

    /**
     * THE rule-type vocabulary, DERIVED from {@link #TYPE}'s declared values rather than
     * re-listed beside them: adding a type is ONE {@code .value(...)} edit.
     */
    public static final List<String> ALL_TYPES = List.copyOf(TYPE.getValues().keySet());

    static {
        // One transaction per save: a rule naming an auth provider holds the providers' references until its row is
        // written (SiteAuthProviderGuards), so a provider deleted meanwhile is refused rather than left named.
        SCHEMA.saveAtomically();
        // AIDEV-NOTE: enforcement lives on the model pipeline, never on a form spec, so
        // the row cannot hold a type outside the vocabulary however it was written (an
        // EnumField does NOT enforce membership on save). The type-specific data is
        // checked on EVERY save through the one home below; only the COMPLETENESS half
        // of that check waits for the rule to be switched on.
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null) {
                return;
            }
            if (row.has(TYPE.getName())) {
                String type = row.get(TYPE);
                if (type == null || !TYPE.isValidValue(type)) {
                    throw Violations.ofField(TYPE.getName(), type,
                        HohenheimMicrocopy.VIOLATIONS.of("access_rule_type_invalid"));
                }
            }
            validateData(row.get(TYPE), row.get(DATA), Boolean.TRUE.equals(row.get(ENABLED)));
            row.set(SEARCH_TEXT, searchTextFor(row.get(TYPE), row.get(DATA)));
        });
    }

    /**
     * THE check on a rule's type-specific data, for BOTH gates: a value that is PRESENT
     * but cannot answer a request is refused whichever way the switch stands, while an
     * ABSENT value is only refused for a rule that is on.
     *
     * AIDEV-NOTE: the two halves are deliberately different. A leaf is born switched off
     * and empty, so refusing absence at save time would refuse the rule the add form just
     * created; garbage is never a draft state, and letting it through meant a nonsense
     * network was only reported later, at the enable gate, by which time the operator had
     * been told the value was accepted.
     *
     * @param enabled whether this save leaves the rule switched on
     * @throws Violations when the data cannot answer a request
     */
    public static void validateData(@Nullable String type, @Nullable Object data, boolean enabled) {
        Map<?, ?> map = data instanceof Map<?, ?> values ? values : Map.of();
        switch (type == null ? "" : type) {
            case TYPE_GROUP -> {
                String satisfy = Texts.trimmedOrNull(map.get(GROUP_SATISFY.getName()));
                if (satisfy != null && !GROUP_SATISFY.isValidValue(satisfy)) {
                    throw Violations.ofField("data." + GROUP_SATISFY.getName(), satisfy,
                        HohenheimMicrocopy.VIOLATIONS.of("access_rule_satisfy_invalid"));
                }
            }
            case TYPE_IP_ALLOW, TYPE_IP_DENY -> {
                String network = Texts.trimmedOrNull(map.get(NETWORK.getName()));
                if (network == null ? enabled : parseNetwork(network) == null) {
                    throw Violations.ofField("data." + NETWORK.getName(),
                        map.get(NETWORK.getName()),
                        HohenheimMicrocopy.VIOLATIONS.of("access_rule_network_invalid"));
                }
            }
            case TYPE_BASIC_AUTH -> {
                String username = Texts.trimmedOrNull(map.get(BASIC_AUTH_USERNAME.getName()));
                // A colon ENDS the userid in the credential a browser sends (RFC 7617),
                // so a username carrying one can never be presented back to this rule.
                if (username != null && username.indexOf(':') >= 0) {
                    throw Violations.ofField("data." + BASIC_AUTH_USERNAME.getName(), username,
                        HohenheimMicrocopy.VIOLATIONS.of("access_rule_username_invalid"));
                }
                if (enabled && (username == null
                        || Texts.trimmedOrNull(map.get(BASIC_AUTH_PASSWORD.getName())) == null)) {
                    throw Violations.ofField("data." + BASIC_AUTH_USERNAME.getName(),
                        map.get(BASIC_AUTH_USERNAME.getName()),
                        HohenheimMicrocopy.VIOLATIONS.of("access_rule_credential_incomplete"));
                }
            }
            case TYPE_AUTH_PROVIDER -> {
                Object raw = map.get(PROVIDER_ID.getName());
                Integer providerId = providerId(raw);
                if (providerId == null && Texts.trimmedOrNull(raw) != null) {
                    throw Violations.ofField("data." + PROVIDER_ID.getName(), raw,
                        HohenheimMicrocopy.VIOLATIONS.of("access_rule_provider_invalid"));
                }
                if (enabled && providerId == null) {
                    throw Violations.ofField("data." + PROVIDER_ID.getName(), null,
                        HohenheimMicrocopy.VIOLATIONS.of("access_rule_provider_missing"));
                }
            }
            case TYPE_SIGNED_LINK -> {
                // Hohenheim makes the secret; a rule switched on without one could only refuse every request.
                if (enabled && Texts.trimmedOrNull(map.get(SIGNED_LINK_SECRET.getName())) == null) {
                    throw Violations.ofField("data." + SIGNED_LINK_SECRET.getName(), null,
                        HohenheimMicrocopy.VIOLATIONS.of("access_rule_signed_link_secret_missing"));
                }
            }
            default -> {
                // An unknown type is already refused above, by the vocabulary check.
            }
        }
    }

    /**
     * Whether a rule of this type judges something only an HTTP request carries (a credential, a session, a signed
     * address), so a raw stream relayed unread can never pass it.
     *
     * @return true for an unknown type too: a rule this build cannot read never rides a stream
     */
    public static boolean needsHttpRequest(@Nullable String type) {
        return switch (type == null ? "" : type) {
            case TYPE_GROUP, TYPE_IP_ALLOW, TYPE_IP_DENY -> false;
            case TYPE_BASIC_AUTH, TYPE_AUTH_PROVIDER, TYPE_SIGNED_LINK -> true;
            default -> true;
        };
    }

    /**
     * Whether only Hohenheim writes a rule of this type, its data being secrets it made and shows once (the signed
     * link's, SignedLinkSecrets), so no generic rule writer may make, retype or rewrite one.
     *
     * @return true for an unknown type too: a rule this build cannot read is never written blind
     */
    public static boolean madeByHohenheim(@Nullable String type) {
        return switch (type == null ? "" : type) {
            case TYPE_GROUP, TYPE_BASIC_AUTH, TYPE_IP_ALLOW, TYPE_IP_DENY, TYPE_AUTH_PROVIDER -> false;
            case TYPE_SIGNED_LINK -> true;
            default -> true;
        };
    }

    /** @return the data schemas of the types a generic rule writer may write, each once */
    public static @NonNull List<Schema> writableDataSchemas() {
        List<Schema> schemas = new ArrayList<>();
        for (EnumField.EnumValue type : TYPE.getValues().values()) {
            Schema schema = type.getSchema();
            if (schema != null && !madeByHohenheim(type.getKey()) && !schemas.contains(schema)) schemas.add(schema);
        }
        return schemas;
    }

    /** @return the stored provider reference as a usable record id, or null */
    private static @Nullable Integer providerId(@Nullable Object value) {
        if (value instanceof Number number) {
            return number.intValue() > 0 ? number.intValue() : null;
        }
        String text = Texts.trimmedOrNull(value);
        if (text == null) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(text);
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException notAnId) {
            return null;
        }
    }

    /** The searchable data values of a rule: its network, its username, its provider id. */
    private static @NonNull String searchTextFor(@Nullable String type, @Nullable Object data) {
        Map<?, ?> map = data instanceof Map<?, ?> values ? values : Map.of();
        StringBuilder text = new StringBuilder(type == null ? "" : type);
        for (String key : List.of(NETWORK.getName(), BASIC_AUTH_USERNAME.getName(),
                PROVIDER_ID.getName(), PROVIDER_REQUIRED_PERMISSION.getName())) {
            String value = Texts.trimmedOrNull(map.get(key));
            if (value != null) {
                text.append(' ').append(value);
            }
        }
        return text.toString();
    }

    /**
     * Parse an address rule into the range it names, reusing zenit's CIDR home
     * ({@link IpRanges}) rather than a second copy of the mask arithmetic.
     *
     * AIDEV-NOTE: literal addresses ONLY (IpRanges is DNS-free and stricter than
     * InetAddress). A hostname or a 3-part shorthand therefore parses to null, which
     * the model refuses at save time and the gate treats as a rule that matches
     * nothing -- never a name lookup on the request path.
     *
     * @return the range, or null when the text is not an address or CIDR block
     */
    public static IpRanges.@Nullable Range parseNetwork(@Nullable String rule) {
        if (rule == null || rule.isBlank()) {
            return null;
        }
        String value = rule.trim();
        int slash = value.indexOf('/');
        try {
            if (slash < 0) {
                byte[] address = IpRanges.parseLiteral(value);
                return address == null ? null : new IpRanges.Range(address, address.length * 8);
            }
            return IpRanges.Range.of(value.substring(0, slash),
                Integer.parseInt(value.substring(slash + 1).trim()));
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /** The rule's type-specific data as a map (never null). */
    public static @NonNull Map<String, Object> dataOf(@NonNull Row row) {
        Object data = row.get(DATA);
        if (data instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) map;
            return typed;
        }
        return Map.of();
    }

    /** Every rule of one access list, in tree-agnostic sort order. */
    public List<Row> findForAccessList(int accessListId) {
        return find().where(ACCESS_LIST_ID.eq(accessListId))
            .orderBy(SORT, SortOrder.ASC)
            .orderBy(ID, SortOrder.ASC)
            .all();
    }

    /** The children of one node (null parent = the list's root children). */
    public List<Row> findChildren(int accessListId, @Nullable Integer parentId) {
        var query = find().where(ACCESS_LIST_ID.eq(accessListId));
        query = parentId == null ? query.and(PARENT_ID.isNull()) : query.and(PARENT_ID.eq(parentId));
        return query.orderBy(SORT, SortOrder.ASC).orderBy(ID, SortOrder.ASC).all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("access rule", "access rules", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("toegangsregel", "toegangsregels", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "AccessRule"; }

    @Override
    public String getTableName() { return "access_rules"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** A rule's change is filed on its access list, whose history lists it. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(AccessListModel.class, row -> row.get(ACCESS_LIST_ID)));
}
