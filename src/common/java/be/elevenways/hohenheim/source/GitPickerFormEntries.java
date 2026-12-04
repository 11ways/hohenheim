package be.elevenways.hohenheim.source;

import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.data.RecordSourceRegistry;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.forms.common.edit.ProviderPick;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Derives the git source picker entries: {@link GitProviderRefField} becomes a
 * select over the registered provider rows, {@link GitRepositoryField} and
 * {@link GitBranchField} become sibling-driven provider picks (repository follows
 * the chosen provider, branch follows provider AND repository). freeText stays on
 * both pickers deliberately -- a listing caps at the provider API's first page,
 * and a path beyond it must remain enterable.
 */
@BlastAutoLoad
public final class GitPickerFormEntries {

    /** Auto-load sentinel; reading it runs the registrations below. */
    public static final boolean LOADED = register();

    private GitPickerFormEntries() {
    }

    private static boolean register() {
        FieldFormEntryRegistry registry = FieldFormEntryRegistry.INSTANCE;

        // The cluster's connections this server does not hold are offered by their code, the server's own and the
        // copies it holds by their row: a picked code is brought here by the field's own coercion (GitConnectionPicks).
        registry.register(GitProviderRefField.class, field -> Select.of(field)
            .options(OptionSource.dynamic(GitPickerFormEntries::providerOptions))
            .note(record -> GitConnectionPicks.SEAM.require().note(record))
            .build());

        registry.register(GitRepositoryField.class, field -> ProviderPick.of(field)
            .providerFromSiblings(new GitRepositoryResolver(), GitSourceSchema.PROVIDER_ID)
            .freeText()
            .build());

        registry.register(GitBranchField.class, field -> ProviderPick.of(field)
            .providerFromSiblings(new GitBranchResolver(), GitSourceSchema.PROVIDER_ID,
                GitSourceSchema.REPOSITORY)
            .freeText()
            .build());

        return true;
    }

    /**
     * The provider rows this audience may pick, resolved per render through the model's
     * RECORD SOURCE -- so the picker and the /manage list answer to the one scope
     * declaration (shared providers plus the ones the principal manages) instead of a
     * second, drifting copy of it.
     *
     * AIDEV-NOTE: an absent source means an empty picker, deliberately. The scoped source
     * is registered SERVER-side (its criteria reads zenit-auth record grants that common
     * code cannot see), so on any platform without it there is no audience question this
     * class could answer honestly -- and offering every stored provider there would be
     * the exact widening the scope exists to prevent. Fails CLOSED.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static @NonNull List<FieldOption<Integer>> providerOptions(@NonNull EditContext ctx) {
        List<FieldOption<Integer>> options = new ArrayList<>();
        RecordSource<?> source = RecordSourceRegistry.INSTANCE.byId(GitProviderModel.MODEL_ID);
        if (source == null) {
            return options;
        }
        List<Row> rows = source.buildQuery(null, null, null, SortOrder.ASC, null,
            ctx.accessContext()).all();
        Set<Integer> held = new LinkedHashSet<>();
        for (Row provider : rows) {
            String name = provider.get(GitProviderModel.NAME);
            FieldOption<Integer> option = FieldOption.of(
                provider.get(GitProviderModel.ID),
                Microcopy.literal(name != null ? name : ""));
            held.add(provider.get(GitProviderModel.ID));
            options.add(withKindIcon(option, provider.get(GitProviderModel.KIND)));
        }
        for (FieldOption<Object> elsewhere : GitConnectionPicks.SEAM.require().elsewhere(ctx, held)) {
            options.add((FieldOption) elsewhere);
        }
        return options;
    }

    /** @return the option drawn with the icon of the connection's kind, as stored ("hohenheim:github") */
    public static <T> @NonNull FieldOption<T> withKindIcon(@NonNull FieldOption<T> option, @Nullable String kind) {
        EnumField.EnumValue value = kind == null ? null : GitProviderModel.KIND.getValues().get(kind);
        Icon icon = value != null ? value.getIcon() : null;
        return icon != null ? option.withIcon(icon.name()) : option;
    }
}
