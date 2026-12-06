package be.elevenways.hohenheim.server.vpn;

import be.elevenways.zenit.common.edit.FormJsonSchema;
import be.elevenways.zenit.common.edit.JsonSchemaType;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The shape of one value NetBird's API takes in a request, as its OpenAPI (0.83) declares it: what a tool argument's
 * JSON schema says, and how a value NetBird answered becomes the value a request sends back.
 *
 * AIDEV-NOTE: NetBird answers a reference as an object ({@code GroupMinimum}: id, name, counts) where its request
 * takes the bare id, so an {@link Kind#IDS} value turns each object into its id; an object or a list of objects keeps
 * only the members its request declares, each turned by its own shape. That one rule lets a change send back the
 * record as it stands with only the given values replaced, never a member NetBird's request does not take.
 *
 * @param kind    what the value is
 * @param values  the values a {@link Kind#CHOICE} takes; empty for every other kind
 * @param members the members of an {@link Kind#OBJECT} or of each item of {@link Kind#OBJECTS}, in the docs' order
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public record NetbirdShape(@NonNull Kind kind, @NonNull List<String> values,
                           @NonNull Map<String, NetbirdShape> members) {

    /** What one value is. */
    public enum Kind {
        TEXT, FLAG, WHOLE, TEXTS, IDS, CHOICE, OBJECT, OBJECTS, USERS_BY_GROUP
    }

    public static final NetbirdShape TEXT = of(Kind.TEXT);
    public static final NetbirdShape FLAG = of(Kind.FLAG);
    public static final NetbirdShape WHOLE = of(Kind.WHOLE);
    public static final NetbirdShape TEXTS = of(Kind.TEXTS);
    /** A list of NetBird ids; an answered object stands for its id. */
    public static final NetbirdShape IDS = of(Kind.IDS);
    /**
     * A rule's authorized_groups: NetBird's map from a group id to the local users it may sign in as, which a tool
     * takes as a typed list of entries ({@code group}, {@code users}).
     */
    public static final NetbirdShape USERS_BY_GROUP = new NetbirdShape(Kind.USERS_BY_GROUP, List.of(),
        Map.of("group", TEXT, "users", TEXTS));

    public NetbirdShape {
        values = List.copyOf(values);
        members = Collections.unmodifiableMap(new LinkedHashMap<>(members));
    }

    private static @NonNull NetbirdShape of(@NonNull Kind kind) {
        return new NetbirdShape(kind, List.of(), Map.of());
    }

    /** @return a text that is one of {@code values} */
    public static @NonNull NetbirdShape choice(@NonNull String @NonNull ... values) {
        return new NetbirdShape(Kind.CHOICE, List.of(values), Map.of());
    }

    /** @return an object of these members, each name followed by its shape */
    public static @NonNull NetbirdShape object(@NonNull Object @NonNull ... members) {
        return new NetbirdShape(Kind.OBJECT, List.of(), membersOf(members));
    }

    /** @return a list of objects of these members, each name followed by its shape */
    public static @NonNull NetbirdShape objects(@NonNull Object @NonNull ... members) {
        return new NetbirdShape(Kind.OBJECTS, List.of(), membersOf(members));
    }

    /** @return a list of objects shaped as this object */
    public @NonNull NetbirdShape listed() {
        if (this.kind != Kind.OBJECT) throw new IllegalStateException("only an object is listed, not " + this.kind);
        return new NetbirdShape(Kind.OBJECTS, List.of(), this.members);
    }

    private static @NonNull Map<String, NetbirdShape> membersOf(@NonNull Object @NonNull [] members) {
        Map<String, NetbirdShape> declared = new LinkedHashMap<>();
        for (int at = 0; at + 1 < members.length; at += 2) {
            declared.put((String) members[at], (NetbirdShape) members[at + 1]);
        }
        return declared;
    }

    /** @return whether a tool takes it as plain JSON rather than a text, a flag, a number or a list of texts */
    public boolean json() {
        return this.kind == Kind.CHOICE || this.kind == Kind.OBJECT || this.kind == Kind.OBJECTS
            || this.kind == Kind.USERS_BY_GROUP;
    }

    /** @return the JSON schema of a value of this shape */
    public @NonNull Map<String, Object> schema() {
        return switch (this.kind) {
            case TEXT -> FormJsonSchema.property(JsonSchemaType.STRING, null, null);
            case FLAG -> FormJsonSchema.property(JsonSchemaType.BOOLEAN, null, null);
            case WHOLE -> FormJsonSchema.property(JsonSchemaType.INTEGER, null, null);
            case TEXTS, IDS -> FormJsonSchema.array(FormJsonSchema.property(JsonSchemaType.STRING, null, null));
            case CHOICE -> FormJsonSchema.property(JsonSchemaType.STRING, this.values, null);
            case OBJECT -> FormJsonSchema.object(this.memberSchemas(), List.of());
            case OBJECTS -> FormJsonSchema.array(FormJsonSchema.object(this.memberSchemas(), List.of()));
            case USERS_BY_GROUP -> FormJsonSchema.array(FormJsonSchema.object(this.memberSchemas(),
                List.of("group", "users")));
        };
    }

    private @NonNull Map<String, Object> memberSchemas() {
        Map<String, Object> properties = new LinkedHashMap<>();
        this.members.forEach((name, shape) -> properties.put(name, shape.schema()));
        return properties;
    }

    /** @return the value a request sends for one NetBird answered in this place, null for none */
    public @Nullable Object requestFrom(@Nullable Object answered) {
        if (answered == null) return null;
        return switch (this.kind) {
            case IDS -> answered instanceof List<?> list ? idsOf(list) : answered;
            case OBJECT -> answered instanceof Map<?, ?> map ? this.memberValues(map) : answered;
            case OBJECTS -> {
                if (!(answered instanceof List<?> list)) yield answered;
                List<Object> items = new ArrayList<>();
                for (Object item : list) items.add(item instanceof Map<?, ?> map ? this.memberValues(map) : item);
                yield items;
            }
            case WHOLE -> answered instanceof Number number ? number.longValue() : answered;
            default -> answered;
        };
    }

    /** @return the value a request sends for one a tool was given in this place, null for none */
    public @Nullable Object requestOfGiven(@Nullable Object given) {
        if (given == null) return null;
        return switch (this.kind) {
            case OBJECT -> given instanceof Map<?, ?> map ? this.givenMembers(map) : given;
            case OBJECTS -> {
                if (!(given instanceof List<?> list)) yield given;
                List<Object> items = new ArrayList<>();
                for (Object item : list) items.add(item instanceof Map<?, ?> map ? this.givenMembers(map) : item);
                yield items;
            }
            case USERS_BY_GROUP -> {
                if (!(given instanceof List<?> entries)) yield given;
                Map<String, Object> byGroup = new LinkedHashMap<>();
                for (Object entry : entries) {
                    if (entry instanceof Map<?, ?> one && one.get("group") instanceof String group) {
                        byGroup.put(group, one.get("users") instanceof List<?> users ? List.copyOf(users) : List.of());
                    }
                }
                yield byGroup;
            }
            default -> given;
        };
    }

    private @NonNull Map<String, Object> givenMembers(@NonNull Map<?, ?> given) {
        Map<String, Object> request = new LinkedHashMap<>();
        given.forEach((name, value) -> {
            NetbirdShape shape = this.members.get(String.valueOf(name));
            request.put(String.valueOf(name), shape == null ? value : shape.requestOfGiven(value));
        });
        return request;
    }

    private @NonNull Map<String, Object> memberValues(@NonNull Map<?, ?> answered) {
        Map<String, Object> request = new LinkedHashMap<>();
        this.members.forEach((name, shape) -> {
            Object value = shape.requestFrom(answered.get(name));
            if (value != null) request.put(name, value);
        });
        return request;
    }

    private static @NonNull List<Object> idsOf(@NonNull List<?> answered) {
        List<Object> ids = new ArrayList<>();
        for (Object item : answered) {
            ids.add(item instanceof Map<?, ?> map ? Objects.requireNonNullElse(map.get("id"), item) : item);
        }
        return ids;
    }
}
