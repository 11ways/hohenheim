package be.elevenways.hohenheim.test.project;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.project.ProjectPeople;
import be.elevenways.hohenheim.server.project.ProjectRoles;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A project's People in a browser: a person's row opens his Change dialog, headed by him, and the dialog's footer
 * removes him from the project through its own confirmation (board FO135 People-Change).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
class ProjectPeopleDialogBrowserTest extends HohenheimTestBase {

    private static final String PREFIX = "people-dialog-";

    @Test
    void theChangeDialogsFooterRemovesThePersonFromTheProject() {
        Row project = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "Feeny"));
        UUID managerId = ApiSupport.user(PREFIX + "manager@people.test", PREFIX + "Manager");
        UUID helperId = ApiSupport.user(PREFIX + "helper@people.test", PREFIX + "Helper");
        ProjectPeople.setRole(TenantConduits.operator(), project, new SubjectTag(GrantSubjectType.USER, managerId),
            ProjectRoles.MANAGER, List.of());
        ProjectPeople.setRole(TenantConduits.operator(), project, new SubjectTag(GrantSubjectType.USER, helperId),
            ProjectRoles.HELPER, List.of(Objects.requireNonNull(ProjectRoles.right("backups"))));

        // 1. The project's People tab lists the Helper; his name is the button that opens his Change dialog.
        navigateToApp("/admin/" + HohenheimSlugs.PROJECTS + "/" + project.get(ProjectModel.ID) + "/page/"
            + HohenheimSlugs.Tab.MEMBERS);
        waitForHydration();
        Locator helperRow = page.locator("button.cms-row-link", new Page.LocatorOptions()
            .setHasText(PREFIX + "Helper"));
        helperRow.click();

        // 2. The dialog is headed by him and asks only what a change asks: no word of inviting anyone.
        Locator dialog = page.locator("form[data-cms-action-input]:visible");
        dialog.waitFor();
        assertThat(page.locator("[data-cms-action-input-head]").innerText()).as("step 2: headed by the person")
            .contains(PREFIX + "helper@people.test");
        assertThat(dialog.innerText()).as("step 2: the change's own help").contains("A Helper needs at least one right")
            .doesNotContain("invited");

        // 3. Its footer's Remove asks its own confirmation and, confirmed, takes him out of the project.
        page.locator("[data-cms-action-input-aside] pl-button").click();
        Locator ok = page.locator("[data-cms-confirm-ok]").last();
        ok.waitFor();
        ok.click();
        page.waitForCondition(() -> page.locator("button.cms-row-link", new Page
            .LocatorOptions().setHasText(PREFIX + "Helper")).count() == 0);
        assertThat(ProjectPeople.peopleOf(List.of(project)).getFirst())
            .as("step 3: he is no longer one of the project's people")
            .noneMatch(person -> person.subject().equals(new SubjectTag(GrantSubjectType.USER, helperId)));

        // 4. Its Add a person says the chosen role's own words under the choice (the roles card's), following the
        //    choice, in place of the long help a tool reads.
        page.locator("pl-button[data-action-id='hohenheim:project_person_set']").first().click();
        Locator add = page.locator("form[data-cms-action-input]:visible");
        add.waitFor();
        add.locator("pl-toggle-group-item[data-value='" + ProjectRoles.HELPER.key() + "']").click();
        page.waitForCondition(() -> add.locator("[data-choice-description]").innerText().contains("Cannot create"));
        assertThat(add.locator("[data-choice-description]").innerText()).as("step 4: the Helper's own words")
            .isEqualTo("Works on the existing servers, with the rights you pick. Cannot create or delete one.");
        add.locator("pl-toggle-group-item[data-value='" + ProjectRoles.CREATOR.key() + "']").click();
        page.waitForCondition(() -> add.locator("[data-choice-description]").innerText().startsWith("Makes"));
        assertThat(add.innerText()).as("step 4: never the tool's long help")
            .doesNotContain("Someone already in the project gets this role");
    }
}
