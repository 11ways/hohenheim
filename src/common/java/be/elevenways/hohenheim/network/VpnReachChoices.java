package be.elevenways.hohenheim.network;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.zenit.common.data.DataItem;
import be.elevenways.zenit.common.data.DataPage;
import be.elevenways.zenit.common.data.DataProvider;
import be.elevenways.zenit.common.data.DataQuery;
import be.elevenways.zenit.common.routing.ParameterDefinition;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the apps of a network of one's own can be given to reach over the VPN, asked of the VPN when the picker opens
 * ({@code VPN_REACH_CHOICES}); a VPN that does not answer says so in the open picker.
 *
 * AIDEV-NOTE: a record on purpose, like GitRepositoryProvider: structural equality keeps an unchanged provider a
 * reactive no-op. What is chosen already is named by the server as the form is drawn (NetworkParts), so
 * {@link #resolve} never asks the VPN.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass(alwaysBundle = true)
public record VpnReachChoices() implements DataProvider {

    @Override
    public @NonNull DataPage load(@NonNull DataQuery query) {
        Map<ParameterDefinition<?>, Object> params = new LinkedHashMap<>();
        if (query.text() != null && !query.text().isBlank()) {
            params.put(HohenheimEndpoints.PROVIDER_TEXT, query.text().strip());
        }
        try {
            DataPage page = HohenheimEndpoints.VPN_REACH_CHOICES.call(null, params);
            return page != null ? page : DataPage.empty();
        } catch (RuntimeException failure) {
            return DataPage.failed(failure, null);
        }
    }

    @Override
    public @Nullable DataItem resolve(@NonNull String value) {
        return value.isBlank() ? null : DataItem.ofText(value);
    }
}
