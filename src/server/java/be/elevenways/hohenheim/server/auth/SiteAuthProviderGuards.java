package be.elevenways.hohenheim.server.auth;

import be.elevenways.hohenheim.ControlPlaneFences;
import be.elevenways.hohenheim.HohenheimCounts;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.SiteAuthProviderModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.cms.CmsSupport;
import be.elevenways.hohenheim.server.orm.PendingDeletes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A site auth provider still named by a live site or by an access rule refuses to go, on
 * every delete lane.
 *
 * AIDEV-NOTE: the consequence of a dangling reference is an OUTAGE, not an exposure --
 * {@code SiteDispatcher} builds {@code FAIL_CLOSED_GATE} for a site whose provider cannot
 * be built and {@code AccessRuleTree} compiles a provider leaf whose provider is gone to
 * an {@code UnknownNode}, so every request to that site is refused rather than let
 * through. Refusing the delete is still right: the operator would otherwise take a site
 * offline from a catalog page that never mentioned it, with the failure surfacing only at
 * the next route load. The refusal is declared here so a criteria delete and a direct
 * save meet it too; the auth-provider delete operation offers the same fact as its availability.
 *
 * AIDEV-NOTE: a rule names its provider inside the type-specific {@code data} JSON, which
 * no backend correlates portably, so the rule half reads the provider-typed rules (a
 * handful) and asks the pending delete's OWN criteria whether any doomed row is among
 * the ids they name -- the dependents are read, the doomed rows never are.
 *
 * AIDEV-NOTE: the in-use decision and the delete are one step every CHOICE of a provider also takes: the delete's
 * transaction and every site or rule write naming a provider hold the providers' references
 * ({@link #serializeReferences}) before they judge, and a choice then refuses a provider that is gone. Neither
 * reference has a foreign key (a rule names its provider inside JSON), so without it a site chosen while the delete
 * counted would point at a deleted provider: an outage at the next route load. On SQLite the write transaction is
 * that step already.
 */
public final class SiteAuthProviderGuards {

    /** THE key every provider delete and every choice of a provider serialize on. */
    private static final LeaseKeys.Singleton REFERENCES = LeaseKeys.singleton(
        HohenheimIds.id("auth_provider_references"), "hohenheim_auth_provider_references");

    private static volatile boolean installed;

    private SiteAuthProviderGuards() {
    }

    /** Install the provider hooks; idempotent, called at the MODULES boot stage. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        SiteAuthProviderModel.SCHEMA.addBeforeRemoveHook(SiteAuthProviderGuards::refuseWhileReferenced);
        SiteModel.SCHEMA.addBeforeValidateHook(SiteAuthProviderGuards::refuseGoneSiteChoice);
        AccessRuleModel.SCHEMA.addBeforeValidateHook(SiteAuthProviderGuards::refuseGoneRuleChoice);
    }

    /**
     * Holds the providers' references until the write transaction ends.
     *
     * @throws DomainRefusal {@code IN_PROGRESS} past the lease wait
     */
    private static void serializeReferences() {
        ControlPlaneFences.hold(Models.get(SiteAuthProviderModel.class), REFERENCES.key());
    }

    /** @throws Violations {@code auth_provider_gone} when the site's write chooses a provider that is gone */
    private static void refuseGoneSiteChoice(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null || !row.isWritten(SiteModel.AUTH_PROVIDER_ID) || row.get(SiteModel.AUTH_PROVIDER_ID) == null) {
            return;
        }
        Integer chosen = row.get(SiteModel.AUTH_PROVIDER_ID);
        serializeReferences();
        if (!exists(chosen)) {
            throw Violations.ofField(SiteModel.AUTH_PROVIDER_ID.getName(), chosen,
                HohenheimMicrocopy.VIOLATIONS.of("auth_provider_gone"));
        }
    }

    /** @throws Violations {@code auth_provider_gone} when the rule's write names a provider that is gone */
    private static void refuseGoneRuleChoice(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null || !(row.isWritten(AccessRuleModel.DATA) || row.isWritten(AccessRuleModel.TYPE))) {
            return;
        }
        Row stored = StoredRows.of(Models.get(AccessRuleModel.class), row);
        Row judged = new Row(row);
        judged.set(AccessRuleModel.TYPE, row.afterWrite(AccessRuleModel.TYPE, stored));
        judged.set(AccessRuleModel.DATA, row.afterWrite(AccessRuleModel.DATA, stored));
        if (!AccessRuleModel.TYPE_AUTH_PROVIDER.equals(judged.get(AccessRuleModel.TYPE))) {
            return;
        }
        Integer chosen = providerIdOf(judged);
        if (chosen == null) {
            return;
        }
        serializeReferences();
        if (!exists(chosen)) {
            throw Violations.ofField("data." + AccessRuleModel.PROVIDER_ID.getName(), chosen,
                HohenheimMicrocopy.VIOLATIONS.of("auth_provider_gone"));
        }
    }

    private static boolean exists(int providerId) {
        return Models.get(SiteAuthProviderModel.class).find().noCache()
            .where(SiteAuthProviderModel.ID.eq(providerId)).first() != null;
    }

    /** @throws Violations {@code auth_provider_in_use} naming the provider, a site and the counts */
    private static void refuseWhileReferenced(@NonNull RemoveFromDatasource context) {
        serializeReferences();
        QueryBuilder<Row> sites = liveSites()
            .where(PendingDeletes.dependents(SiteModel.AUTH_PROVIDER, context));
        long siteCount = sites.count();
        long ruleCount = 0;
        Row doomedByRule = null;
        Set<Integer> named = providerIdsNamedByRules();
        if (!named.isEmpty()) {
            QueryBuilder<Row> doomedProviders = Models.get(SiteAuthProviderModel.class).find()
                .where(SiteAuthProviderModel.ID.in(named));
            Criteria doomed = PendingDeletes.criteria(context);
            if (doomed != null) {
                doomedProviders.where(doomed);
            }
            doomedByRule = doomedProviders.first();
            if (doomedByRule != null) {
                ruleCount = rulesNaming(doomedByRule.get(SiteAuthProviderModel.ID));
            }
        }
        if (siteCount == 0 && ruleCount == 0) {
            return;
        }
        Row firstSite = siteCount > 0 ? sites.first() : null;
        Row provider = firstSite != null ? firstSite.get(SiteModel.AUTH_PROVIDER) : doomedByRule;
        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("auth_provider_in_use")
            .withArg("name", provider != null
                ? String.valueOf((Object) provider.get(SiteAuthProviderModel.NAME)) : "")
            .withArg("sites", HohenheimCounts.of("sites", siteCount))
            .withArg("rules", HohenheimCounts.of("access_rules", ruleCount)));
    }

    /** The provider ids every provider-typed access rule names, dangling ones included. */
    public static @NonNull Set<Integer> providerIdsNamedByRules() {
        Set<Integer> ids = new LinkedHashSet<>();
        for (Row rule : providerRules().all()) {
            Integer id = providerIdOf(rule);
            if (id != null) {
                ids.add(id);
            }
        }
        return ids;
    }

    /** @return how many access rules name this provider */
    public static long rulesNaming(@Nullable Integer providerId) {
        return providerId == null ? 0 : rulesNamingAmong(List.of(providerId)).getOrDefault(providerId, 0L);
    }

    /**
     * How many access rules name each asked provider, off ONE read of the provider-typed rules (a rule names its
     * provider inside its data JSON, see the class note): what a page of providers asks instead of a read per row.
     *
     * @return provider id to its rule count; a provider no rule names is absent
     */
    public static @NonNull Map<Integer, Long> rulesNamingAmong(@NonNull Collection<Integer> providerIds) {
        Map<Integer, Long> counts = new HashMap<>();
        if (providerIds.isEmpty()) {
            return counts;
        }
        List<Row> rules = providerRules().all();
        for (Integer providerId : providerIds) {
            long count = rulesNaming(providerId, rules);
            if (count > 0) {
                counts.put(providerId, count);
            }
        }
        return counts;
    }

    /** @return how many of these access rules are auth-provider rules naming this provider */
    public static long rulesNaming(@Nullable Integer providerId, @NonNull Iterable<Row> rules) {
        if (providerId == null) {
            return 0;
        }
        long count = 0;
        for (Row rule : rules) {
            if (AccessRuleModel.TYPE_AUTH_PROVIDER.equals(rule.get(AccessRuleModel.TYPE))
                    && providerId.equals(providerIdOf(rule))) {
                count++;
            }
        }
        return count;
    }

    /** @return the provider a rule's data names, or null when absent or unreadable */
    public static @Nullable Integer providerIdOf(@NonNull Row rule) {
        Object raw = AccessRuleModel.dataOf(rule).get(AccessRuleModel.PROVIDER_ID.getName());
        return RawValues.parsedInt(raw);
    }

    private static @NonNull QueryBuilder<Row> providerRules() {
        return Models.get(AccessRuleModel.class).find()
            .where(AccessRuleModel.TYPE.eq(AccessRuleModel.TYPE_AUTH_PROVIDER));
    }

    private static @NonNull QueryBuilder<Row> liveSites() {
        return Models.get(SiteModel.class).find();
    }
}
