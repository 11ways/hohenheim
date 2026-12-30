package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * A thing of a machine that Hohenheim keeps on unless a person switched it off (the memory guard, sshd refusing every
 * password): the choice, who made it and when, on the record the machine is driven through, told to it in the call.
 *
 * @param key      the capabilities key of the choice
 * @param argument server_set's argument, {@link #ON} or {@link #OFF}
 * @param verb     the helper's arm that switches it
 * @param unknown  the violation's key for a word that is neither
 * @param settles  asks the machine on the record given, unsaved
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record MachineSwitch(@NonNull String key, @NonNull String argument, PrivilegedHelper.@NonNull Verb verb,
                            @NonNull String unknown, @NonNull BiConsumer<Row, Instant> settles) {

    public static final String ON = "on";
    public static final String OFF = "off";

    /** What was chosen for a machine, by whom and when; on by nobody where nothing was. */
    public record Chosen(boolean on, @Nullable String by, @Nullable Instant at) {

        /** @return whether a person chose it, rather than nobody */
        public boolean made() {
            return this.at != null;
        }
    }

    /**
     * server_set's argument: judged before anything is written; the machine is told in this call.
     *
     * @throws Violations naming the argument for a word that is neither on nor off, or a helper too old for it
     */
    public @NonNull Runnable fromTool(@NonNull Row server, @Nullable Object text) {
        if (text == null) {
            return () -> { };
        }
        String asked = String.valueOf(text).trim();
        if (!asked.equals(ON) && !asked.equals(OFF)) {
            throw Violations.ofField(this.argument, text, HohenheimMicrocopy.VIOLATIONS.of(this.unknown)
                .withArg("value", asked));
        }
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        Microcopy refused = through == null ? null : PrivilegedHelperCheck.verbRefusal(through, this.verb);
        if (refused != null) {
            throw Violations.ofField(this.argument, text, refused);
        }
        return () -> this.switchTo(server, asked.equals(ON));
    }

    /** Stores the choice with who made it on the record the machine is driven through, and tells the machine now. */
    public void switchTo(@NonNull Row server, boolean on) {
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        if (through == null) {
            return;
        }
        Instant at = Now.instant();
        ServerRecords.change(through.get(HostModel.ID), stored ->
            HostPreflight.recordKeyed(stored, Map.of(this.key, HeldSetting.chosen(on ? ON : OFF, at)), at));
        ServerRecords.Pass pass = ServerRecords.Pass.over(through.get(HostModel.ID));
        if (pass != null) {
            this.settles.accept(pass.copy(), at);
            ServerRecords.change(through.get(HostModel.ID), stored -> pass.putOn(stored, at));
        }
    }

    /** @return what was chosen for the record's machine; on for nothing, or a choice this build does not know */
    public @NonNull Chosen chosenOf(@NonNull Row record) {
        if (!(HostPreflight.storedMap(record, null).get(this.key) instanceof Map<?, ?> stored)) {
            return new Chosen(true, null, null);
        }
        return new Chosen(!OFF.equals(stored.get("choice")), HeldSetting.by(stored),
            HeldSetting.instant(stored.get("at")));
    }
}
