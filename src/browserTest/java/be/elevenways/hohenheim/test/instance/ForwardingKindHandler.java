package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.host.StorageNeed;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.app.PutOnlineGroup;
import be.elevenways.hohenheim.app.PutOnlineReach;
import be.elevenways.hohenheim.instance.DeviceHolder;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.instance.GitSourceLane;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.KindListFact;
import be.elevenways.hohenheim.server.instance.SnapshotPause;
import be.elevenways.hohenheim.server.instance.HostPreparation;
import be.elevenways.hohenheim.server.instance.ImportedSettings;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.SpecFeature;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * THE base of every test fake wrapping a real kind: each kind fact is the wrapped kind's answer, so a fake overrides
 * only what it swaps (its runtime, its host prep, a refusal).
 *
 * AIDEV-NOTE: a new method on {@link InstanceKindHandler} (or its supertypes) is forwarded HERE, once;
 * KindHandlerForwardingDriftTest fails until it is, and fails for a wrapping fake that does not extend this.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public abstract class ForwardingKindHandler implements InstanceKindHandler {

    protected final @NonNull InstanceKindHandler real;

    protected ForwardingKindHandler(@NonNull InstanceKindHandler real) {
        this.real = real;
    }

    @Override public @NonNull Identifier typeId() { return this.real.typeId(); }
    @Override public @NonNull String getDisplayName() { return this.real.getDisplayName(); }
    @Override public @NonNull Microcopy getLabel() { return this.real.getLabel(); }
    @Override public @Nullable Microcopy getDescription() { return this.real.getDescription(); }
    @Override public @Nullable Schema getSchema() { return this.real.getSchema(); }
    @Override public @Nullable Icon getIcon() { return this.real.getIcon(); }
    @Override public @Nullable BadgeColor color() { return this.real.color(); }
    @Override public @NonNull HohenheimMicrocopy labelScope() { return this.real.labelScope(); }
    @Override public @NonNull HohenheimMicrocopy descriptionScope() { return this.real.descriptionScope(); }
    @Override public @Nullable PutOnlineGroup putOnlineGroup() { return this.real.putOnlineGroup(); }

    @Override
    public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
        return this.real.runtimeFor(serverName);
    }

    @Override
    public @NonNull InstanceSpec specFor(int instanceId, @NonNull Map<String, Object> settings) {
        return this.real.specFor(instanceId, settings);
    }

    @Override
    public @NonNull InstanceSpec storedSpecFor(int instanceId, @NonNull Map<String, Object> settings) {
        return this.real.storedSpecFor(instanceId, settings);
    }

    @Override public boolean tenantAuthored() { return this.real.tenantAuthored(); }
    @Override public @NonNull WorkloadIsolation isolation() { return this.real.isolation(); }
    @Override public boolean releaseManaged() { return this.real.releaseManaged(); }
    @Override public boolean runsNothing() { return this.real.runsNothing(); }
    @Override public @Nullable Microcopy leadNote(@NonNull Row instance) { return this.real.leadNote(instance); }
    @Override public @NonNull List<KindListFact> listFacts() { return this.real.listFacts(); }

    @Override
    public @NonNull Map<Integer, Map<String, Object>> listValues(@NonNull Collection<Integer> apps) {
        return this.real.listValues(apps);
    }

    @Override
    public @NonNull List<RecordReadLines.Line> readLines(@NonNull Row app, @NonNull AccessContext access) {
        return this.real.readLines(app, access);
    }

    @Override public @NonNull GitSourceLane gitSourceLane() { return this.real.gitSourceLane(); }
    @Override public @NonNull Map<String, Object> releaseSettings() { return this.real.releaseSettings(); }
    @Override public boolean deploysSource(@NonNull Row instance) { return this.real.deploysSource(instance); }
    @Override public boolean generatedOnly() { return this.real.generatedOnly(); }
    @Override public boolean isApp() { return this.real.isApp(); }
    @Override public @NonNull Microcopy madeFrom(@NonNull Map<String, Object> settings) { return this.real.madeFrom(settings); }
    @Override public @Nullable Microcopy madeFromNote() { return this.real.madeFromNote(); }
    @Override public @NonNull Set<String> supportedRuntimes() { return this.real.supportedRuntimes(); }

    @Override
    public @Nullable Class<? extends InstanceRuntime> driverOn(@NonNull String hostRuntime) {
        return this.real.driverOn(hostRuntime);
    }

    @Override public boolean supportsDevices() { return this.real.supportsDevices(); }
    @Override public @Nullable DeviceHolder deviceHolder() { return this.real.deviceHolder(); }
    @Override public boolean supportsInstallMedia() { return this.real.supportsInstallMedia(); }
    @Override public boolean supportsTemplateCapture() { return this.real.supportsTemplateCapture(); }

    @Override
    public boolean allowsBlankImage(@NonNull Map<String, Object> settings) {
        return this.real.allowsBlankImage(settings);
    }

    @Override
    public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
        return this.real.defaultFootprintMb(settings);
    }

    @Override
    public @NonNull Map<String, String> prepareForDeploy(int instanceId, @NonNull String serverName,
                                                         @NonNull Map<String, Object> settings) {
        return this.real.prepareForDeploy(instanceId, serverName, settings);
    }

    @Override
    public @Nullable Integer appPort(@NonNull Map<String, Object> settings) {
        return this.real.appPort(settings);
    }

    @Override
    public boolean prepareImage(int instanceId, @NonNull String serverName, @NonNull Map<String, Object> settings,
                                @NonNull Consumer<Microcopy> said) {
        return this.real.prepareImage(instanceId, serverName, settings, said);
    }

    @Override
    public @Nullable Integer volumeOwnerUid(int instanceId, @NonNull String serverName) {
        return this.real.volumeOwnerUid(instanceId, serverName);
    }

    @Override public boolean supportsVolumes() { return this.real.supportsVolumes(); }
    @Override public boolean usesRuntimeImage() { return this.real.usesRuntimeImage(); }
    @Override public boolean requiresRuntimeImage() { return this.real.requiresRuntimeImage(); }
    @Override public boolean supportsSiteUpstream() { return this.real.supportsSiteUpstream(); }
    @Override public boolean rootIsPoolFolder() { return this.real.rootIsPoolFolder(); }
    @Override public @NonNull Egress egress() { return this.real.egress(); }

    @Override
    public boolean keepsMountsReadOnly(@NonNull Map<String, Object> settings) {
        return this.real.keepsMountsReadOnly(settings);
    }

    @Override
    public boolean writesAsServerNumbers(@NonNull Map<String, Object> settings) {
        return this.real.writesAsServerNumbers(settings);
    }

    @Override
    public @NonNull PutOnlineReach reachOf(@NonNull Map<String, Object> settings) {
        return this.real.reachOf(settings);
    }

    @Override public @NonNull List<PutOnlineReach> putOnlineReaches() { return this.real.putOnlineReaches(); }
    @Override public @NonNull List<String> portSettings() { return this.real.portSettings(); }
    @Override public @Nullable Object publishedPorts(@NonNull Map<String, Object> settings) {
        return this.real.publishedPorts(settings);
    }

    @Override
    public void requirePlaceableOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                   boolean declaresVolumes) {
        this.real.requirePlaceableOn(serverName, settings, declaresVolumes);
    }

    @Override
    public void requireImageOn(@NonNull String serverName, @NonNull Map<String, Object> settings) {
        this.real.requireImageOn(serverName, settings);
    }

    @Override
    public @NonNull SnapshotPause snapshotPause(@NonNull Row instance, @Nullable GamePackage declared) {
        return this.real.snapshotPause(instance, declared);
    }

    @Override public boolean volumesOverwrittenInPlace() { return this.real.volumesOverwrittenInPlace(); }

    @Override public @NonNull NamedVolumes namedVolumes() { return this.real.namedVolumes(); }

    @Override
    public @NonNull Map<String, NamedVolume> namedVolumesToMove(int instanceId, @NonNull Map<String, ?> settings) {
        return this.real.namedVolumesToMove(instanceId, settings);
    }

    @Override
    public @NonNull Map<String, Object> withoutNamedVolumes(@NonNull Map<String, ?> settings) {
        return this.real.withoutNamedVolumes(settings);
    }

    @Override
    public @Nullable Microcopy foldersRefusal(@NonNull Row instance) {
        return this.real.foldersRefusal(instance);
    }

    @Override public boolean keepsOwnDisk() { return this.real.keepsOwnDisk(); }
    @Override public @NonNull StorageNeed storageNeed() { return this.real.storageNeed(); }
    @Override public @NonNull Microcopy restarted() { return this.real.restarted(); }

    @Override
    public boolean deliversAnywhere(@NonNull SpecFeature feature) {
        return this.real.deliversAnywhere(feature);
    }

    @Override
    public @Nullable Object restartBound(@NonNull Map<String, Object> settings) {
        return this.real.restartBound(settings);
    }

    @Override
    public @NonNull List<ProgramNeed> programsNeeded(@NonNull Map<String, Object> settings) {
        return this.real.programsNeeded(settings);
    }

    @Override
    public @NonNull ImportedSettings takeOverImported(@NonNull String serverName,
                                                      @NonNull Map<String, Object> settings,
                                                      @NonNull AccessContext caller) {
        return this.real.takeOverImported(serverName, settings, caller);
    }

    @Override
    public @Nullable HostPreparation missingImageOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                                    @Nullable Row runtimeImage) {
        return this.real.missingImageOn(serverName, settings, runtimeImage);
    }

    @Override
    public void awaitServing(int instanceId) throws IOException {
        this.real.awaitServing(instanceId);
    }

    @Override
    public @NonNull Serving serving(int instanceId) {
        return this.real.serving(instanceId);
    }

    @Override
    public @NonNull List<PortPublication> publishedOutsideItsNetwork(@NonNull Map<String, Object> settings) {
        return this.real.publishedOutsideItsNetwork(settings);
    }
}
