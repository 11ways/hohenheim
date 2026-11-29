package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.StarterTemplate;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The versions of one template the chooser shows as ONE card ("WordPress", not six PHP versions).
 *
 * AIDEV-NOTE: a family is read off the template NAME: "Family (variant)" names the same app in another version, the
 * spelling the starter seeders use (WordPressTemplateSeeder.templateName). It is presentation only: nothing stores or
 * enforces it, and a template named otherwise is a family of one. The current member is the last in name order, so the
 * newest version is offered first and the others stay one click away on the chosen card.
 *
 * @param name    the family's name: the template name without its "(variant)" suffix
 * @param members the family's templates in name order, never empty
 * @author Jelle De Loecker
 * @since  0.9.0
 */
record TemplateFamily(@NonNull String name, @NonNull List<Row> members) {

    /** @return the templates this viewer may create from, folded into families, in name order */
    static @NonNull List<TemplateFamily> of(@NonNull PanelRequest request) {
        Criteria scope = TenantScopes.INSTANCE_TEMPLATES.criteria(request.access());
        QueryBuilder<Row> query = Models.get(InstanceTemplateModel.class).find();
        return folded((scope == null ? query : query.where(scope)).orderBy(InstanceTemplateModel.NAME, SortOrder.ASC)
            .all());
    }

    /**
     * @return the templates a linked server keeps, as this server last heard of them, folded into families in name
     *         order; one it could not read is none (it names no family)
     */
    static @NonNull List<TemplateFamily> heldOf(@NonNull String server) {
        List<Row> kept = new ArrayList<>();
        for (KeptRow template : ClusterLists.rows(Models.get(InstanceTemplateModel.class),
                InstanceTemplateModel.MODEL_ID)) {
            if (template.peer().equals(server) && template.readable()) {
                kept.add(template);
            }
        }
        kept.sort(Comparator.comparing(template -> String.valueOf((Object) template.get(InstanceTemplateModel.NAME))));
        return folded(kept);
    }

    /** @return the templates, in name order, folded into families */
    private static @NonNull List<TemplateFamily> folded(@NonNull List<Row> templates) {
        Map<String, List<Row>> families = new LinkedHashMap<>();
        for (Row template : templates) {
            String name = familyName(String.valueOf((Object) template.get(InstanceTemplateModel.NAME)));
            families.computeIfAbsent(name, ignored -> new ArrayList<>()).add(template);
        }
        List<TemplateFamily> folded = new ArrayList<>(families.size());
        families.forEach((name, members) -> folded.add(new TemplateFamily(name, List.copyOf(members))));
        return folded;
    }

    /** @return the name without a trailing " (variant)" */
    static @NonNull String familyName(@NonNull String templateName) {
        int open = templateName.lastIndexOf(" (");
        return open > 0 && templateName.endsWith(")") ? templateName.substring(0, open) : templateName;
    }

    /** @return the member the card opens: the newest version */
    @NonNull Row current() {
        return this.members.get(this.members.size() - 1);
    }

    /** @return the current member's description, empty when it has none */
    @NonNull String description() {
        Object description = this.current().get(InstanceTemplateModel.DESCRIPTION);
        return description == null ? "" : String.valueOf(description);
    }

    /**
     * The card's one line: a starter family (one Hohenheim ships) reads its shipped line, keyed by the family name;
     * every other family reads its current member's own description.
     *
     * AIDEV-NOTE: a starter template's stored description is the catalogue's long form (images, ports, volumes) and
     * stays as stored; seeders only add rows, so a shipped line keyed by the family reaches existing installs without
     * rewriting their templates. A starter family whose line is missing reads its description, and the chooser test
     * pins that the shipped families have one.
     */
    @NonNull Microcopy cardLine() {
        if (InstanceTemplateModel.SOURCE_STARTER.equals(this.current().get(InstanceTemplateModel.SOURCE))) {
            return HohenheimMicrocopy.PUT_ONLINE.of(cardKey(this.name), "card")
                .withFallback(this.description());
        }
        return Microcopy.literal(this.description());
    }

    /** @return the catalogue key of a starter family's card line: its name in lower snake case (SlugText's fold) */
    static @NonNull String cardKey(@NonNull String familyName) {
        return SlugText.slugify(familyName, "_");
    }

    /** @return the icon the family's card wears: its starter's own, else the generic template icon */
    @NonNull Icon icon() {
        return iconOf(this.current());
    }

    /** @return the icon a template wears: its starter family's own, else the generic template icon */
    static @NonNull Icon iconOf(@NonNull Row template) {
        boolean seeded = InstanceTemplateModel.SOURCE_STARTER.equals(template.get(InstanceTemplateModel.SOURCE));
        StarterTemplate starter = seeded
            ? StarterTemplate.ofFamily(familyName(String.valueOf((Object) template.get(InstanceTemplateModel.NAME))))
            : null;
        return starter == null ? Icon.of(StarterTemplate.TEMPLATE_ICON) : starter.icon();
    }

    /** @return whether a template of this id is one of the members */
    boolean contains(@Nullable Object templateId) {
        for (Row member : this.members) {
            if (member.get(InstanceTemplateModel.ID).equals(templateId)) {
                return true;
            }
        }
        return false;
    }
}
