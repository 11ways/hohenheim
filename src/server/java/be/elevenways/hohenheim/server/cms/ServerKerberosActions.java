package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.instance.KerberosKdc;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Objects;

/**
 * A server's Kerberos for the NFS folders of other machines it mounts, as an operation: its realm, the domain owners are
 * mapped by name in, its KDCs and its host keytab, or taken away with a blank realm (RemoteFolders.setKerberos holds
 * the mechanism).
 *
 * AIDEV-NOTE: no screen of its own yet, as the storage areas' (StorageAreaActions): the server_kerberos_set tool sets
 * it; the folder's page says what it means for the folder's files. Never a silent take-over: settings on the server
 * Hohenheim did not write are refused in the helper's words naming them, unless take_over says so (RemoteFolders).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ServerKerberosActions {

    static final StringField REALM = StringField.builder("realm")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kerberos_realm"))
        .help(HohenheimMicrocopy.HELP.of("kerberos_realm")).build();

    static final StringField DOMAIN = StringField.builder("domain")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kerberos_domain"))
        .help(HohenheimMicrocopy.HELP.of("kerberos_domain")).build();

    static final StringField KDCS = StringField.builder("kdcs")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kerberos_kdcs"))
        .help(HohenheimMicrocopy.HELP.of("kerberos_kdcs")).build();

    static final StringField KEYTAB = StringField.builder("keytab").secret()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kerberos_keytab"))
        .help(HohenheimMicrocopy.HELP.of("kerberos_keytab")).build();

    static final StringField KEYTAB_FROM = StringField.builder("keytab_from")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kerberos_keytab_from"))
        .help(HohenheimMicrocopy.HELP.of("kerberos_keytab_from")).build();

    static final BooleanField TAKE_OVER = BooleanField.builder("take_over").defaultValue(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kerberos_take_over"))
        .help(HohenheimMicrocopy.HELP.of("kerberos_take_over")).build();

    /**
     * @param realm      the realm; blank takes the settings away
     * @param domain     the idmapd domain
     * @param kdcs       the KDCs, a comma list
     * @param keytab     the host keytab, base64; blank keeps the stored one
     * @param keytabFrom where a KDC app keeps the host keytab instead, {@code <app code>:<secret>} (KerberosKdc)
     * @param takeOver   whether settings on the server that Hohenheim did not write are taken over
     */
    record Settings(@Nullable String realm, @Nullable String domain, @Nullable String kdcs, @Nullable String keytab,
                    @Nullable String keytabFrom, boolean takeOver) {

        @Override
        public String toString() {
            return "Settings[" + this.realm + " " + this.domain + " " + this.kdcs + " " + this.takeOver + "]";
        }
    }

    /** Sets a server's Kerberos for NFS folders, or takes it away. */
    static final Operation<Row, Settings, Microcopy> SET = StorageAreaActions.onServer("set_server_kerberos")
        .command(CmsCommands.EXTERNAL)
        .input(OperationInput.of(FormSpec.builder().add(REALM).add(DOMAIN).add(KDCS).add(KEYTAB).add(KEYTAB_FROM)
            .add(TAKE_OVER).build(), Settings.class, values -> new Settings(values.get(REALM), values.get(DOMAIN),
                values.get(KDCS), revealed(values.get(KEYTAB.getName())), values.get(KEYTAB_FROM),
                Boolean.TRUE.equals(values.get(TAKE_OVER))))
            .component(KEYTAB_FROM.getName(), "keytabFrom").component(TAKE_OVER.getName(), "takeOver"))
        .result(Microcopy.class).register();

    static {
        OperationHandlers.attach(SET).handle(call -> {
            Settings input = Objects.requireNonNull(call.input());
            String keytab = input.keytab();
            if (input.keytabFrom() != null && !input.keytabFrom().isBlank()) {
                keytab = KerberosKdc.keytabFrom(KEYTAB_FROM.getName(), input.keytabFrom(),
                    keytab != null && !keytab.isBlank(), call.access());
            }
            return RemoteFolders.setKerberos(call.subject(), input.realm(), input.domain(), input.kdcs(), keytab,
                input.takeOver());
        });
    }

    /** @return a secret entry's text: its form hands it as a Secret */
    private static @Nullable String revealed(@Nullable Object value) {
        return value instanceof Secret secret ? secret.reveal() : value == null ? null : String.valueOf(value);
    }

    private ServerKerberosActions() {
    }
}
