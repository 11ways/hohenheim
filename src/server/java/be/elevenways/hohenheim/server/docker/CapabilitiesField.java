package be.elevenways.hohenheim.server.docker;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.docker.ContainerHardening.Profile;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.coerce.PrimitiveCoercion;
import be.elevenways.zenit.common.edit.Array;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.orm.field.ListField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.validation.ValidationContext;
import be.elevenways.zenit.common.validation.ValidationResult;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The capabilities a container workload declares on top of its kind's profile: the one settings field, form control
 * and judgement of {@link ContainerHardening#DECLARABLE} that a stack service and a Docker container app share.
 *
 * AIDEV-NOTE: a class of its own because FieldFormEntryRegistry is keyed by the exact field class, so a kind's derived
 * settings form draws the same chips-with-the-allow-list control the stack service form draws. The chips only suggest;
 * the field's validator refuses a name outside the allow-list in words, and {@link ContainerHardening#declaring} stays
 * THE authority at the create funnel, so this class reads the allow-list and never keeps a second one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class CapabilitiesField extends ListField<String> {

    /** The settings key every container kind declares its capabilities under. */
    public static final String SETTING = "capabilities";

    /** Auto-load sentinel; reading it runs the registration below. */
    public static final boolean LOADED = register();

    private CapabilitiesField(@NonNull Builder builder) {
        super(builder);
    }

    private static boolean register() {
        FieldFormEntryRegistry.INSTANCE.register(CapabilitiesField.class, CapabilitiesField::entry);
        return true;
    }

    /** @return a fresh settings field judging what is declared against {@code base} */
    public static @NonNull CapabilitiesField field(@NonNull Profile base) {
        Builder builder = new Builder();
        builder.itemField(StringField.builder().name("capability").build());
        builder.name(SETTING)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(SETTING))
            .help(HohenheimMicrocopy.HELP.of(SETTING))
            .validator((List<String> declared, ValidationContext context) -> {
                Microcopy refused = refusal(base, declared);
                return refused == null ? ValidationResult.valid() : ValidationResult.invalid(refused);
            });
        return (CapabilitiesField) builder.build();
    }

    /** @return the chips over the allow-list a capabilities list is edited with */
    public static @NonNull Array<String> entry(@NonNull ListField<String> field) {
        return Array.of(field, field.getItemField())
            .tags()
            .options(OptionSource.of(options()))
            .build();
    }

    /**
     * @return the words refusing {@code declared}, or null when every name in it is declarable on top of {@code base};
     *     case, a {@code CAP_} prefix and blanks are forgiven as {@link ContainerHardening#declaring} forgives them
     */
    public static @Nullable Microcopy refusal(@NonNull Profile base, @Nullable List<?> declared) {
        if (declared == null) {
            return null;
        }
        try {
            ContainerHardening.declaring(base, "this workload", names(declared));
            return null;
        } catch (ContainerHardening.Refused notDeclarable) {
            return HohenheimMicrocopy.VIOLATIONS.of("capability_not_declarable")
                .withArg("capabilities", String.join(", ", ContainerHardening.DECLARABLE.keySet()));
        }
    }

    /**
     * Refuses settings whose declared capabilities a deploy could not honour, before anything of the deploy runs.
     *
     * @throws Violations {@code capability_not_declarable} on {@code settings.capabilities}
     */
    public static void requireDeclarable(@NonNull Profile base, @NonNull Map<String, ?> settings) {
        List<String> declared = declaredIn(settings);
        Microcopy refused = refusal(base, declared);
        if (refused != null) {
            throw Violations.ofField("settings." + SETTING, declared, refused);
        }
    }

    /**
     * The profile a RESOLVED spec runs with: {@code base} plus the declaration, degrading to {@code base} when the
     * stored declaration is not satisfiable.
     *
     * AIDEV-NOTE: found 2026-08-07 by ContainerHardeningTest's refusal journey (then on StackServiceKind). A kind's
     * specFor runs on EVERY resolve -- stop, status and DESTROY included -- so a throw here made a workload carrying an
     * illegal capability UNDELETABLE, the same trap the stack teardown path already refuses to fall into for
     * nftables. Degrading is safe because it can only ever NARROW: the container is created from this profile, so the
     * worst case is the baseline. The REFUSAL is not lost, it moved to the places that are about authoring a
     * declaration -- the field's validator (the forms and the tools) -- and to where a deploy starts
     * ({@link #requireDeclarable} for a container app, {@code StackInstances.deploy} through
     * {@code StackServiceKind.hardeningFor}), all reading {@link ContainerHardening#declaring}, so there is one
     * definition and no second copy of the rule.
     */
    public static @NonNull Profile resolved(@NonNull Profile base, @NonNull String name,
                                            @NonNull Map<String, ?> settings) {
        try {
            return ContainerHardening.declaring(base, name, declaredIn(settings));
        } catch (ContainerHardening.Refused notDeclarable) {
            Blast.log("HARDENING:", name, "declares a capability that is not declarable; resolving it with the bare"
                + " baseline so it stays stoppable and deletable -", notDeclarable.getMessage());
            return base;
        }
    }

    /** @return the capability names the settings declare, as stored */
    public static @NonNull List<String> declaredIn(@NonNull Map<String, ?> settings) {
        return PrimitiveCoercion.toTextList(settings.get(SETTING));
    }

    private static @NonNull List<String> names(@NonNull List<?> declared) {
        List<String> names = new ArrayList<>();
        for (Object entry : declared) {
            names.add(String.valueOf(entry));
        }
        return names;
    }

    /** The allow-list as options; the names are policy tokens, never localized. */
    private static @NonNull List<FieldOption<String>> options() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (String capability : ContainerHardening.DECLARABLE.keySet()) {
            options.add(FieldOption.of(capability, Microcopy.literal(capability)));
        }
        return options;
    }

    private static final class Builder extends ListField.Builder<String> {

        @Override
        public ListField<String> buildField() {
            return new CapabilitiesField(this);
        }
    }
}
