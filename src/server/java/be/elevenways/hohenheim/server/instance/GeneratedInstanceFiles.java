package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * The attribution guard for instance config files a system authored: the same DERIVED-never-submitted discipline as
 * {@code GeneratedDnsRecords}, over the SAME shared {@link GeneratedRows} scope, and the renderers that write such a
 * file's content at staging.
 *
 * AIDEV-NOTE: the certificate hand-over (CertificateHandOvers) writes generated rows whose content is EMPTY: the chain
 * and key are read from the certificate at every staging, so a private key is never copied into instance_files, which
 * a linked master keeps a record of. A row of a source without a renderer (a velocity.toml the game-domains
 * materializer once generated) stages its stored content, read-only until GameDomains.adoptGeneratedProxyFiles hands
 * it over at boot.
 *
 * @author Jelle De Loecker
 */
public final class GeneratedInstanceFiles {

    private static volatile boolean installed;

    /** Per generating source, what writes its files' content at staging. */
    private static final Map<String, Function<Row, String>> RENDERERS = new ConcurrentHashMap<>();

    private GeneratedInstanceFiles() {
    }

    /** Install the attribution invariant on the InstanceFileModel write pipeline. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        GeneratedRows.installGuards(InstanceFileModel.SCHEMA, InstanceFileModel.class,
            new GeneratedRows.Columns(InstanceFileModel.GENERATED_BY,
                InstanceFileModel.GENERATED_FOR_MODEL, InstanceFileModel.GENERATED_FOR_ID,
                InstanceFileModel.GENERATED_AT),
            "file_generated_readonly", "file_generated_attribution");
    }

    /**
     * Declares what writes the content of the files {@code source} generates; one renderer per source.
     *
     * @throws IllegalStateException when another renderer already holds the source
     */
    public static void renders(@NonNull String source, @NonNull Function<Row, String> renderer) {
        Function<Row, String> held = RENDERERS.putIfAbsent(source, renderer);
        if (held != null && held != renderer) {
            throw new IllegalStateException("Generated instance files of '" + source + "' already have a renderer");
        }
    }

    /** @return the content a generated file is staged with, null for a file staged from its own stored content */
    public static @Nullable String rendered(@NonNull Row file) {
        String source = file.get(InstanceFileModel.GENERATED_BY);
        Function<Row, String> renderer = source == null ? null : RENDERERS.get(source);
        return renderer == null ? null : renderer.apply(file);
    }
}
