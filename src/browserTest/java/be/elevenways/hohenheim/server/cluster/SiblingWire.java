package be.elevenways.hohenheim.server.cluster;

import be.elevenways.zenit.common.orm.datasource.Row;

/** What a master's status answer tells a server it manages, carried to that server's side of the link. */
public final class SiblingWire {

    private SiblingWire() {
    }

    /** @return the answer's part about siblings, as the asking server reads it */
    public static Object toldTo(Row asking) {
        return LinkedServers.ownStatus(asking).get(SiblingServers.KEY);
    }

    public static void heard(Object told) {
        SiblingServers.heard(told);
    }
}
