package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A panel resource's delete as an operation ({@link PanelRecordWrites#deletion}) asks that resource's own delete who
 * may and runs it, so a resource taking it as its own delete would ask itself without end: the panel refuses that
 * wiring when its entries are built, in words, and every entry Hohenheim declares passes.
 *
 * AIDEV-NOTE: found 2026-12-08 building the local network page, which took an operation of its own instead
 * (SharedFolderUseParts.DELETE notes the StackOverflowError it met the same way).
 */
class PanelRecordDeletionTest extends HohenheimHttpTestBase {

    @Test
    void aResourceTakingItsOwnDeletionAsItsDeleteIsRefusedWhenThePanelIsBuilt() {
        // 1. The networks' deletion as the networks' own delete: refused naming the resource and the operation, with
        //    what to give it instead.
        PanelResource<Row> looped = PanelResource.builder(HohenheimIds.id("network_looped"), HohenheimSlugs.NETWORKS,
                NetworkParts.NETWORK)
            .label(HohenheimMicrocopy.OWN_NETWORK.of("net_plural"))
            .reads(ResourceReads.rows())
            .writes(ResourceMutations.rows().delete(NetworkParts.DELETE).build())
            .build();
        Throwable refused = catchThrowable(() -> PanelRecordWrites.requireNoOwnDeletion(List.of(looped)));
        assertThat(refused).as("step 1: THE ASSERTION, refused at the panel's build, never a StackOverflowError")
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Panel resource hohenheim:network_looped takes hohenheim:delete_network"
                + " (PanelRecordWrites.deletion) as its own delete, and that deletion asks this resource's delete who"
                + " may and runs it: it would ask itself without end. Give the resource a row delete, or an operation"
                + " with an authority of its own.");

        // 2. POSITIVE ANCHOR: the same deletion as the delete of a resource of another slug asks that other resource,
        //    so it passes; the refusal is about the loop, not about deletions as deletes.
        PanelResource<Row> elsewhere = PanelResource.builder(HohenheimIds.id("network_elsewhere"),
                HohenheimSlugs.NETWORKS + "-elsewhere", NetworkParts.NETWORK)
            .label(HohenheimMicrocopy.OWN_NETWORK.of("net_plural"))
            .reads(ResourceReads.rows())
            .writes(ResourceMutations.rows().delete(NetworkParts.DELETE).build())
            .build();
        PanelRecordWrites.requireNoOwnDeletion(List.of(elsewhere));
    }
}
