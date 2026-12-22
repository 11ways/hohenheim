package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.data.DataItem;
import be.elevenways.zenit.common.data.DataPage;
import be.elevenways.zenit.common.result.DryResult;
import be.elevenways.zenit.common.validation.Violations;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Answers the picker of what a network's apps reach over the VPN ({@code VPN_REACH_CHOICES}): each choice by its name
 * and range with the VPN network it stands in, those holding the typed text; a VPN that is not connected or does not
 * answer is said in the picker, in the refusal's own words.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VpnReachHandlers {

    private VpnReachHandlers() {
    }

    public static void init() {
        HohenheimEndpoints.VPN_REACH_CHOICES.setHandler(conduit -> {
            String typed = conduit.getParameter(HohenheimEndpoints.PROVIDER_TEXT);
            String text = typed == null ? "" : BlastString.lower(typed.strip());
            try {
                List<DataItem> items = new ArrayList<>();
                for (VpnReaches.Choice choice : VpnReaches.choices()) {
                    if (BlastString.lower(choice.label() + " " + choice.network()).contains(text)) {
                        items.add(new DataItem(choice.id(), choice.label(), choice.network(), null, null, null, null,
                            Map.of()));
                    }
                }
                return new DryResult<>(DataPage.singlePage(items));
            } catch (Violations unanswered) {
                return new DryResult<>(DataPage.failed(unanswered, null));
            }
        });
    }
}
