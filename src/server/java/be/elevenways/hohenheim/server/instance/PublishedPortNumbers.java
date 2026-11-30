package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.orm.seed.SeedContext;
import be.elevenways.zenit.server.orm.seed.Seeder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Boot wiring for the one-time numbering of the published ports an app was made with but never given a host port (an
 * app made from a template before its create claimed them, {@link PortPublications#publish}), so its game package's
 * asks, its game address and its Overview read the port it is published on.
 *
 * AIDEV-NOTE: the number takes effect at the app's next deploy; until then its server still listens on the port the
 * daemon picked, and a read of a game app says that nothing answered on the new number (InstanceFigures.Untold).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PublishedPortNumbers implements Seeder {

    public PublishedPortNumbers() {
    }

    @Override
    public void seed(@NonNull SeedContext ctx) {
        ctx.once("hohenheim.instances.published-port-numbers", PublishedPortNumbers::numberUnnumbered);
    }

    /** Every app holding a published port without a host port gets them all claimed; a refusal leaves that app alone. */
    public static void numberUnnumbered() {
        for (Row app : Models.get(InstanceModel.class).find().all()) {
            List<PublishedPort> ports;
            try {
                ports = PublishedPort.of(InstanceModel.settingsOf(app));
            } catch (Violations unspelled) {
                // A refused port spelling publishes nothing; the deploy says why.
                continue;
            }
            if (ports.stream().allMatch(port -> port.hostPort() != null)) {
                continue;
            }
            try {
                PortPublications.publish(app, ports);
            } catch (Violations refused) {
                Blast.log("PORTS: the published ports of instance", app.get(InstanceModel.ID),
                    "keep no host port -", refused.getMessage());
            }
        }
    }
}
