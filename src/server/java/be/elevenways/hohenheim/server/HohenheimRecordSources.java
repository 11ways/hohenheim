package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.SystemUserModel;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.resource.ActivitySources;
import be.elevenways.zenit.common.ZenitModule;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.data.RecordSourceHandle;
import be.elevenways.zenit.common.data.RecordSourceRegistry;
import be.elevenways.zenit.common.orm.query.criteria.CompositeCriteria;
import be.elevenways.zenit.common.orm.query.criteria.CompositeOperator;

/**
 * The record sources no panel entry carries: the system users and the activity feeds of both dashboards. A
 * {@link ZenitModule} (not class-load wiring) because {@code RecordSource.of} resolves model singletons, which only
 * exist after the MODELS boot stage.
 *
 * AIDEV-NOTE: a model whose admin entry is a panel resource needs no source here: zenit-cms derives one
 * (CmsRecordSources). One that needs a projection, a subtitle or a sort beside that is declared in AdminSources, where
 * the edit link and inline create can be spelled too; one scoped per principal in ManagePanel.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class HohenheimRecordSources implements ZenitModule {

    public static final Identifier SPAMSERVICE_SYSTEM_USERS =
        HohenheimIds.id("spamservice_system_users");

    /** The spamservice system user's source ({@link #SPAMSERVICE_SYSTEM_USERS}), bound by {@link #register()}. */
    public static final RecordSourceHandle SPAMSERVICE_SYSTEM_USER_SOURCE =
        RecordSourceHandle.declare(SPAMSERVICE_SYSTEM_USERS);

    private static final RecordSourceHandle SYSTEM_USERS = RecordSourceHandle.declare(SystemUserModel.MODEL_ID);

    @Override
    public void init() {
        register();
    }

    /**
     * Idempotent registration, run by every boot: a source the registry still holds is kept, one a restored registry
     * lost is registered again.
     */
    public static synchronized void register() {
        RecordSourceRegistry.INSTANCE.registerOwned(SYSTEM_USERS,
            () -> RecordSource.of(SystemUserModel.REF)
                .search(SystemUserModel.NAME)
                .permission(HohenheimSources.ADMIN_ACCESS)
                .build());

        RecordSourceRegistry.INSTANCE.registerOwned(SPAMSERVICE_SYSTEM_USER_SOURCE,
            () -> RecordSource.of(SystemUserModel.REF)
                .id(SPAMSERVICE_SYSTEM_USERS)
                .search(SystemUserModel.NAME)
                .baseCriteria(() -> new CompositeCriteria(CompositeOperator.AND,
                    SystemUserModel.OBSOLETE.eq(false),
                    SystemUserModel.NAME.eq("spamservice"),
                    SystemUserModel.UID.gt(0)))
                .permission(HohenheimSources.ADMIN_ACCESS)
                .notForAssistants("the one pick of the spam service's own system user, a narrowed copy of the"
                    + " system users list that is listed")
                .build());

        // The admin dashboard's recent-activity records widget: the shared
        // zenit-cms factory registers "zenit.activity" over the /admin panel.
        ActivitySources.register(HohenheimSlugs.ADMIN, HohenheimSources.ADMIN_ACCESS);
        // The /manage landing's Recent band: the entries about records each reader may see.
        ActivitySources.registerViewable(HohenheimSlugs.MANAGE);
    }
}
