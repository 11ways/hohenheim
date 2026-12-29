package be.elevenways.hohenheim.test;

import be.elevenways.domino.server.ServerDominoFormData;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.InstanceVariableLine;
import be.elevenways.protoblast.common.http.Uri;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.conduit.ConduitAttributes;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.http.body.FormSubmissionRawValues;
import be.elevenways.zenit.test.support.EndpointConduit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An app's Variables tab read as its page renders it, and its buttons pressed at the address each was drawn with, so a
 * line's press carries the item its own copy names.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class TabPresses {

    private TabPresses() {
    }

    /** @return what the tab hands its template for this reader */
    public static @NonNull Map<String, Object> variables(@NonNull String panel, @NonNull Object app,
                                                         @NonNull AccessContext access) {
        ActionResult<?> tab = PanelResourceCalls.tab(panel, HohenheimSlugs.INSTANCES, app,
            HohenheimSlugs.Tab.VARIABLES, access).result();
        assertThat(tab).as("the Variables tab of app %s on %s", app, panel).isInstanceOf(RenderTemplateResult.class);
        return ((RenderTemplateResult) tab).get();
    }

    /** @return the tab's lines, in order */
    @SuppressWarnings("unchecked")
    public static @NonNull List<InstanceVariableLine> lines(@NonNull String panel, @NonNull Object app,
                                                            @NonNull AccessContext access) {
        return (List<InstanceVariableLine>) variables(panel, app, access).get("lines");
    }

    /** @return the line of the app's variable of that name */
    public static @NonNull InstanceVariableLine line(@NonNull String panel, @NonNull Object app, @NonNull String key,
                                                     @NonNull AccessContext access) {
        return lines(panel, app, access).stream().filter(line -> line.at().equals("variable:" + key)).findFirst()
            .orElseThrow(() -> new AssertionError("the tab lists no variable " + key));
    }

    /** Presses the heading's Set a variable with what its dialog asks. */
    public static PanelResourceCalls.@NonNull Answer set(@NonNull String panel, @NonNull Object app,
                                                         @NonNull Map<String, String> fields,
                                                         @NonNull AccessContext access) {
        return press((InvokeActionState) variables(panel, app, access).get("set"), fields, access);
    }

    /** Posts a drawn button to its own address, confirmed, with the fields its dialog asks. */
    public static PanelResourceCalls.@NonNull Answer press(@Nullable InvokeActionState action,
                                                           @NonNull Map<String, String> fields,
                                                           @NonNull AccessContext access) {
        assertThat(action).as("the button is drawn").isNotNull();
        return pressAt(action.target().toString(), fields, access);
    }

    /** Posts the button a page drew with this address, confirmed, with the fields its dialog asks. */
    public static PanelResourceCalls.@NonNull Answer pressAt(@NonNull String target, @NonNull Map<String, String> fields,
                                                             @NonNull AccessContext access) {
        String[] address = target.split("\\?", 2);
        String[] path = address[0].split("/");
        EndpointConduit conduit = EndpointConduit.at(address[0])
            .withAttribute(ConduitAttributes.PRINCIPAL, access.principal())
            .setParameter(CmsEndpoints.PANEL_PARAM, path[1])
            .setParameter(CmsEndpoints.RESOURCE_PARAM, path[2])
            .setParameter(CmsEndpoints.ACTION_PARAM, path[path.length - 1]);
        Uri.parseQueryString(address[1]).forEach((name, value) -> conduit.setQueryParam(name, value.getFirst()));
        ServerDominoFormData data = new ServerDominoFormData();
        data.append(CmsConfirmation.FIELD, CmsConfirmation.PLAIN_PROOF);
        fields.forEach(data::append);
        conduit.setBody(FormSubmissionRawValues.fromFormData(data));
        ActionResult<?> result = conduit.handle(CmsEndpoints.INVOKE);
        return new PanelResourceCalls.Answer(result, conduit.status);
    }
}
