package be.elevenways.hohenheim.server.cms;

import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.delivery.server.cms.MailWayResource;
import be.elevenways.zenit.delivery.server.ways.MailWayModel;

import java.util.List;

/**
 * The writes an assistant calls on how this Hohenheim's mail leaves (zenit-delivery's {@link MailWayResource}, listed
 * in Settings, Notifications): through that list's own form and its try before a save.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class MailWayParts {

    /** A way's create and change; a try dials out, so neither holds a transaction of its own around it. */
    public static final PanelRecordWrites WRITES = PanelRecordWrites.of("mail_way", MailWayModel.MODEL_ID,
            MailWayResource.SUBJECT, MailWayModel.ID, MailWayResource.SLUG)
        .settings(List.of(MailWayModel.NAME))
        .setting(MailWayResource.KIND_ENTRY, MailWayModel.KIND)
        .settings(List.of(MailWayModel.ADDRESS, MailWayModel.PORT, MailWayModel.TOKEN))
        .byWord(MailWayModel.ENCRYPTION)
        .settings(List.of(MailWayModel.USERNAME, MailWayModel.PASSWORD, MailWayModel.SENDER))
        .createsOutsideTransaction()
        .changesAs(CmsCommands.EXTERNAL)
        .build();

    /** A way's delete; the ways behind it carry on. */
    public static final Operation<Row, Void, Integer> DELETE = PanelRecordWrites.deletion("mail_way",
        MailWayResource.SUBJECT, MailWayResource.SLUG);

    private MailWayParts() {
    }
}
