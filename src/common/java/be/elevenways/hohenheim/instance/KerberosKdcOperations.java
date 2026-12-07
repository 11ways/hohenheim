package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * The acts of an app made from the "Kerberos KDC" starter template: a database dumped by kdb5_util loaded into it with
 * its master key, and a principal's keytab kept as a secret of the app; by tool (app_kerberos).
 *
 * AIDEV-NOTE: the gate asks config on the app; that only an administrator may run them (the realm's keys pass
 * through both) and every refusal before a change are the handler's (KerberosKdcOperationHandlers, KerberosKdc).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class KerberosKdcOperations {

    private static final OperationCommand COMMAND = OperationCommand.perSubject(InstanceOperations.KEYS)
        .execution(CommandExecution.OUTSIDE_TRANSACTION);

    /** The dump's path in the app, as its Files tab shows it: a file uploaded into its load folder. */
    public static final StringField DUMP = StringField.builder("dump").required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kdc_dump"))
        .help(HohenheimMicrocopy.HELP.of("kdc_dump"))
        .placeholder("/var/lib/krb5kdc-load/realm.dump").monospace().build();

    /**
     * The path in the app of the stash file of the KDC the dump was made on, uploaded into its load folder as that KDC
     * keeps it; blank keeps the app's own master key. The key itself never travels as an argument.
     */
    public static final StringField STASH = StringField.builder("stash")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kdc_stash"))
        .help(HohenheimMicrocopy.HELP.of("kdc_stash"))
        .placeholder("/var/lib/krb5kdc-load/stash").monospace().build();

    /** The principal whose keytab is kept. */
    public static final StringField PRINCIPAL = StringField.builder("principal").required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kdc_principal"))
        .help(HohenheimMicrocopy.HELP.of("kdc_principal"))
        .placeholder("nfs/nas.example.org").monospace().build();

    /** The key of the app's secret variable the keytab is kept under; blank for one named after the principal. */
    public static final StringField SECRET = StringField.builder("secret")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kdc_keytab_secret"))
        .help(HohenheimMicrocopy.HELP.of("kdc_keytab_secret"))
        .placeholder("KEYTAB_NFS_NAS_EXAMPLE_ORG").monospace().build();

    private static final FormSpec LOAD_INPUT = FormSpec.builder().add(DUMP).add(STASH).build();

    private static final FormSpec KEYTAB_INPUT = FormSpec.builder().add(PRINCIPAL).add(SECRET).build();

    /**
     * What a load asks.
     *
     * @param dump  the dump's path in the app
     * @param stash the path in the app of the dumped KDC's stash file, null to keep the app's master key
     */
    public record LoadInput(@Nullable String dump, @Nullable String stash) {
    }

    /**
     * What a keytab export asks.
     *
     * @param principal the principal
     * @param secret    the secret variable's key, null for the one named after the principal
     */
    public record KeytabInput(@Nullable String principal, @Nullable String secret) {
    }

    /**
     * What a load answers.
     *
     * @param principals  the principals the loaded database holds, by name
     * @param masterKey   whether the app took the dumped KDC's master key
     * @param before      where the dump of the database it replaced lies in the app, null when it held none
     * @param dump        the loaded dump's path in the app's load folder
     * @param dumpRemoved whether that dump was removed from the load folder; false leaves a file holding every
     *                    principal's keys there, which the answer says
     */
    @HawkeyeClass
    public record Loaded(@NonNull List<String> principals, boolean masterKey, @Nullable String before,
                         @NonNull String dump, boolean dumpRemoved) {

        /** @return the count of principals, as a run records an outcome */
        @Override
        public @NonNull String toString() {
            return this.principals.size() + " principals";
        }
    }

    /**
     * What a keytab export answers; never the keytab itself.
     *
     * @param principal the principal, with its realm
     * @param secret    the key of the app's secret variable that holds the keytab, in base64
     * @param keys      how many keys the keytab holds (one per encryption type)
     * @param kvno      the key version they carry, unchanged by the export
     */
    @HawkeyeClass
    public record KeytabKept(@NonNull String principal, @NonNull String secret, int keys, int kvno) {

        /** @return the principal and the secret, as a run records an outcome */
        @Override
        public @NonNull String toString() {
            return this.principal + " in " + this.secret;
        }
    }

    /**
     * Loads a kdb5_util dump into the KDC app, verified by reading its principals back and a key out of it with the
     * master key.
     */
    public static final Operation<Row, LoadInput, Loaded> LOAD_DUMP =
        Operation.declare(HohenheimIds.id("load_kdc_dump"))
            .happened(OperationSentences.of("load_kdc_dump"))
            .label(HohenheimMicrocopy.HOHENHEIM.of("load_kdc_dump_label"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("load_kdc_dump_description"))
            .icon(Icon.of("file-import"))
            .one(InstanceOperations.INSTANCE)
            .verb(OperationVerb.RESTORE)
            .assistantNoun("app_kerberos")
            .gate(InstanceOperations.gate(HohenheimCapabilities.CONFIG))
            .input(OperationInput.of(LOAD_INPUT, LoadInput.class,
                values -> new LoadInput(values.get(DUMP), values.get(STASH))))
            .result(Loaded.class)
            .command(COMMAND)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** Keeps a principal's keytab, its keys unchanged, as a secret variable of the KDC app. */
    public static final Operation<Row, KeytabInput, KeytabKept> EXPORT_KEYTAB =
        Operation.declare(HohenheimIds.id("export_kdc_keytab"))
            .happened(OperationSentences.of("export_kdc_keytab"))
            .label(HohenheimMicrocopy.HOHENHEIM.of("export_kdc_keytab_label"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("export_kdc_keytab_description"))
            .icon(Icon.of("key"))
            .one(InstanceOperations.INSTANCE)
            .verb(OperationVerb.ADD)
            .assistantNoun("app_kerberos")
            .gate(InstanceOperations.gate(HohenheimCapabilities.CONFIG))
            .input(OperationInput.of(KEYTAB_INPUT, KeytabInput.class,
                values -> new KeytabInput(values.get(PRINCIPAL), values.get(SECRET))))
            .result(KeytabKept.class)
            .command(COMMAND)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    private KerberosKdcOperations() {
    }
}
