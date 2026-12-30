package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import java.util.List;
import java.util.Map;

/** What a master's status answer tells a server it manages, carried to that server's side of the link. */
public final class SiblingWire {

    private SiblingWire() {
    }

    /** @return a server this one is linked to, stored */
    public static Row linked(String name, String address, LinkRole role) {
        Row row = Models.get(LinkedServerModel.class).createEmptyRow();
        row.set(LinkedServerModel.NAME, name);
        row.set(LinkedServerModel.BASE_URL, address);
        row.set(LinkedServerModel.ROLE, role.token());
        Models.get(LinkedServerModel.class).save(row);
        return row;
    }

    /** @return the answer's part about siblings, as the asking server reads it */
    public static Object toldTo(Row asking) {
        return LinkedServers.ownStatus(asking).get(SiblingServers.KEY);
    }

    public static void heard(Object told) {
        SiblingServers.heard(told);
    }

    /** @return the addresses a master's answer to {@code asking} wants spared without saying whose they are */
    public static Object spared(Row asking) {
        return LinkedServers.ownStatus(asking).get(SiblingServers.SPARED_KEY);
    }

    public static void heardSpared(Object told) {
        SiblingServers.heardSpared(told);
    }

    /** Takes in what a linked server's status answer says it holds of IPv6, as the minute's call does. */
    public static void holds(Row server, List<String> networks) {
        HeldNetworks.heard(server.get(LinkedServerModel.BASE_URL), Map.of(HeldNetworks.KEY, networks), false);
    }

    /** @return what a master's answer to {@code asking} says its other servers hold */
    public static Object siblingsHold(Row asking) {
        return LinkedServers.ownStatus(asking).get(HeldNetworks.SIBLINGS_KEY);
    }

    /** Takes in what a master says its other servers hold. */
    public static void siblingsHold(Row master, Object told) {
        HeldNetworks.heard(master.get(LinkedServerModel.BASE_URL), Map.of(HeldNetworks.SIBLINGS_KEY, told), true);
    }
}
