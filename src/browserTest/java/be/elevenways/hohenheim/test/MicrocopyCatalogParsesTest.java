package be.elevenways.hohenheim.test;

import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.format.MessageParseException;
import be.elevenways.protoblast.common.i18n.format.ZenitMessageFormat;
import be.elevenways.zenit.microcopy.Translation;
import be.elevenways.zenit.server.microcopy.CatalogVariant;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import org.junit.jupiter.api.Test;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every shipped microcopy message must PARSE: one unparseable source (an unescaped
 * literal brace, e.g. a doc string mentioning template placeholders) throws
 * {@link MessageParseException} at render time and takes the WHOLE page's form template
 * down with it -- the VM instance form was unrenderable over three help texts that
 * contained a literal {@code {{KEY}}}. Literal braces are spelled {@code \{}.
 */
class MicrocopyCatalogParsesTest {

    /** The placeholders whose value is a cause standing on its own: a message's own sentences or a raw detail. */
    private static final List<String> SENTENCE_PLACEHOLDERS = List.of("reason", "why");

    @Test
    void everyShippedMicrocopyMessageParses() {
        ShippedCatalogs loader = new ShippedCatalogs();
        List<String> failures = new ArrayList<>();
        int parsed = 0;
        for (String tag : List.of("en", "nl")) {
            LocaleChain chain = LocaleChain.ofTags(tag);
            for (String key : loader.keysFor(chain)) {
                for (Translation candidate : loader.variants(key, chain).stream().map(Translation::of).toList()) {
                    String source = candidate.getSource();
                    if (source == null) {
                        continue;
                    }
                    try {
                        ZenitMessageFormat.parseUncached(source);
                        parsed++;
                    } catch (MessageParseException broken) {
                        failures.add(tag + " '" + key + "': " + broken.getMessage()
                            + " -- source: " + source);
                    }
                }
            }
        }
        assertThat(parsed)
            .as("the classpath catalogs were actually loaded (a zero count would make"
                + " this test vacuous)")
            .isGreaterThan(1000);
        assertThat(failures)
            .as("every shipped microcopy message parses; escape literal braces as \\{")
            .isEmpty();
    }

    /**
     * en and nl must be SYMMETRIC per (key, scope) pair: a key present in one catalog
     * and absent from the other resolves to the key itself for that audience, which
     * renders as a raw token on the page instead of a translation.
     *
     * AIDEV-NOTE: pairs, not bare keys -- the catalogs are FILTERED, so one key legitimately
     * carries a different entry per scope and a bare-key comparison would call the catalogs
     * symmetric while an individual scope was missing (which is exactly what
     * {@code status}/{@code spamservice} was: present in en, absent from nl, undetected).
     */
    @Test
    void theEnglishAndDutchCatalogsCoverTheSameKeysAndScopes() throws Exception {
        // Scoped to THIS repo's own catalogs on purpose: the shared classpath merges every
        // framework module's catalog, and a module's asymmetry is not this suite's to judge.
        Path resources = Path.of("src/server/resources");
        assertThat(Files.isDirectory(resources))
            .as("the check needs the hohenheim project dir as its working directory").isTrue();
        ShippedCatalogs loader;
        try (URLClassLoader own = new URLClassLoader(
                new URL[] {resources.toUri().toURL()}, null)) {
            loader = new ShippedCatalogs("META-INF/microcopy/", own);
            TreeSet<String> english = pairsOf(loader, "en");
            TreeSet<String> dutch = pairsOf(loader, "nl");
            assertSymmetric(english, dutch);
        }
    }

    private static void assertSymmetric(TreeSet<String> english, TreeSet<String> dutch) {
        assertThat(english).as("the en catalog was actually loaded").hasSizeGreaterThan(1000);
        assertThat(dutch).as("the nl catalog was actually loaded").hasSizeGreaterThan(1000);

        TreeSet<String> untranslated = new TreeSet<>(english);
        untranslated.removeAll(dutch);
        TreeSet<String> orphaned = new TreeSet<>(dutch);
        orphaned.removeAll(english);

        assertThat(untranslated).as("en entries with no nl counterpart").isEmpty();
        assertThat(orphaned).as("nl entries with no en counterpart").isEmpty();
    }

    /**
     * Every {@code test_failed} variant must render the reason its call site passes.
     *
     * AIDEV-NOTE: the three "Send test" buttons (notification channel, backup target,
     * git provider) all hand this key a {@code reason} arg. An entry without the
     * placeholder still resolves -- the arg is simply dropped -- so the operator reads
     * "Test delivery failed" and has nothing to act on, and nothing else fails. The
     * notification_channel entry lost its placeholder in a catalog rewrite and stayed
     * that way undetected, which is what this test exists to catch.
     */
    @Test
    void everyTestFailedVariantNamesItsReason() throws Exception {
        Path resources = Path.of("src/server/resources");
        assertThat(Files.isDirectory(resources))
            .as("the check needs the hohenheim project dir as its working directory").isTrue();

        List<String> missing = new ArrayList<>();
        int checked = 0;

        try (URLClassLoader own = new URLClassLoader(
                new URL[] {resources.toUri().toURL()}, null)) {
            ShippedCatalogs loader = new ShippedCatalogs("META-INF/microcopy/", own);

            for (String tag : List.of("en", "nl")) {
                for (Translation candidate
                        : loader.variants("test_failed", LocaleChain.ofTags(tag)).stream()
                            .map(Translation::of).toList()) {
                    String source = candidate.getSource();

                    if (source == null) {
                        continue;
                    }
                    checked++;

                    if (!source.contains("{$reason}")) {
                        missing.add(tag + " '" + source + "'");
                    }
                }
            }
        }
        assertThat(checked).as("the test_failed variants were actually loaded")
            .isGreaterThanOrEqualTo(6);
        assertThat(missing)
            .as("every test_failed variant renders the {$reason} its caller passes")
            .isEmpty();
    }

    /**
     * A cause embedded as {@code {$reason}} or {@code {$why}} stands on its own, so the text around it adds no period;
     * one embedded as {@code {$cause}} is a clause, so the text around it closes it and never ends on it.
     *
     * AIDEV-NOTE: these placeholders carry another message's words (a refusal, a FileFailure's sentences, which end
     * in their own period) or a failure's raw detail; "{$reason}." rendered "... the host needs a look.." in both
     * languages (2026-12-07). Text that follows the cause goes BEFORE it ("... by hand. What went wrong:
     * {$reason}"); a clause the outer sentence closes with its own period is passed as {@code {$cause}} instead.
     */
    @Test
    void anEmbeddedReasonIsNeverFollowedByAPeriod() throws Exception {
        Path resources = Path.of("src/server/resources");
        assertThat(Files.isDirectory(resources))
            .as("the check needs the hohenheim project dir as its working directory").isTrue();
        Pattern embedded = Pattern.compile("\\{\\$(" + String.join("|", SENTENCE_PLACEHOLDERS) + ")(\\s[^}]*)?}(.?)");
        Pattern clause = Pattern.compile("\\{\\$cause(\\s[^}]*)?}\\s*$");
        List<String> unclosed = new ArrayList<>();
        int clauses = 0;
        List<String> doubled = new ArrayList<>();
        int embeddings = 0;
        try (URLClassLoader own = new URLClassLoader(new URL[] {resources.toUri().toURL()}, null)) {
            ShippedCatalogs loader = new ShippedCatalogs("META-INF/microcopy/", own);
            // 1. Every variant of every key of THIS repo's own catalogs, in both languages.
            for (String tag : List.of("en", "nl")) {
                LocaleChain chain = LocaleChain.ofTags(tag);
                for (String key : loader.keysFor(chain)) {
                    for (Translation candidate : loader.variants(key, chain).stream().map(Translation::of).toList()) {
                        String source = candidate.getSource();
                        if (source == null) {
                            continue;
                        }
                        Matcher found = embedded.matcher(source);
                        while (found.find()) {
                            embeddings++;
                            if (".".equals(found.group(3))) {
                                doubled.add(tag + " '" + key + "': " + source);
                            }
                        }
                        if (source.contains("{$cause")) {
                            clauses++;
                            if (clause.matcher(source).find()) {
                                unclosed.add(tag + " '" + key + "': " + source);
                            }
                        }
                    }
                }
            }
        }
        // 2. The catalogs embed causes at all (a zero count would make this vacuous), and never one before a period.
        assertThat(embeddings).as("embedded reasons were actually found").isGreaterThan(300);
        assertThat(doubled)
            .as("an embedded {$reason}/{$why} ends its sentence itself: move the text after it before it, or pass a"
                + " clause as {$cause}")
            .isEmpty();
        // 3. A clause is closed by the text that embeds it: a value that can be a sentence is a {$reason} instead.
        assertThat(clauses).as("embedded clauses were actually found").isGreaterThan(10);
        assertThat(unclosed)
            .as("an embedded {$cause} is a clause the text around it closes: one that ends a text is a {$reason}")
            .isEmpty();
    }

    /**
     * Each key of this repo's catalogs whose date is said in the framework's sentence form ("Thu 17 Dec 03:00"), by
     * scope, held to the panel pages that draw it: every date a read or a tool answer says is in the house form
     * ({@code style=numeric}, "2026-12-17 03:00"), as the database read's nightly dump was not (LE6).
     */
    private static final Set<String> PANEL_SENTENCE_DATES = Set.of("access_log.access_log_date_time",
        "access_log.access_log_stopped", "alert.cert_expiring_body", "app_health.title_stopped_since",
        "app_health.title_stopped_since_by", "app_list.held_band", "app_list.held_band_addresses",
        "app_list.held_band_attached_databases", "app_list.held_band_backups", "app_list.held_band_certificates",
        "app_list.held_band_database_engines", "app_list.held_band_databases", "app_list.held_band_redirects",
        "app_list.held_band_servers", "app_list.held_band_sites", "app_list.held_band_snapshots",
        "app_list.held_band_stacks", "app_list.held_band_templates", "app_list.held_band_variables",
        "app_list.held_band_volumes", "app_list.held_last_seen", "app_network.app_network_range",
        "attention_detail.error_stopped_on", "attention_detail.server_ssh_penalties_other",
        "attention_detail.server_ssh_penalties_refused", "backup_target.added_by_on", "backup_target.added_on",
        "backup_target.failing_since", "backup_target.room_read_lead", "backup_target.try_ok",
        "backup_target.borg_at", "backup_target.borg_last_backup_at", "backup_target.borg_last_backup_of",
        "backup_target.borg_last_shown", "backup_target.borg_last_shown_at", "backup_target.borg_silent_since",
        "backup_target.borg_shown_to", "attention_detail.control_plane_backup_stale",
        "instance_files.borg_files_modified", "backup_target.borg_checked_at",
        "instance_backup.borg_list_silent", "instance_backup.borg_silent_body",
        "certificate.last_renewal_failed_at", "certificate.moment_ago", "held_app.held_app_silent_since",
        "held_app.held_app_state_at", "held_app.server_silent_since_line", "instance_device.gone_body",
        "instance_device.row_unplugged",
        "instance_migrate.move_server_certificate_carried", "instance_schedule.step_execution",
        "linked_server.linked_server_code_issued", "linked_server.linked_server_code_waiting",
        "linked_server.linked_server_managed_from", "linked_server.linked_server_since_date",
        "linked_server.linked_server_state_not_answering", "linked_server.linked_server_state_refusing",
        "local_network.ln_because_added_on", "outside_check.figure_since", "outside_check.uptime_asked",
        "own_network.net_vpn_unanswered_title", "server_overview.screen_unreachable_lead",
        "site_domains.lead_https_until", "spamservice.answered_last", "spamservice.answered_last_ago",
        "spamservice.key_set", "spamservice.last_accepted", "spamservice.last_answered",
        "spamservice.not_answering_statement", "spamservice.own_settings_read", "spamservice.use_last",
        "speed.speed_add_ahead", "speed.speed_chart_x", "speed.speed_chart_x_time", "speed.speed_known_told_at");

    /**
     * A date a read or a tool answer says reads in the house form, year first in digits: a placeholder naming no
     * style says a moment as a sentence on a page does, which only the panel keys mapped above may.
     *
     * AIDEV-NOTE: a new key with a date that names no style fails here until it names {@code style=numeric} or is
     * mapped as drawn only by a panel page; a mapped key that names a style since fails as stale. The map was made by
     * following each key to where it is drawn (2026-12-17); a key a read or tool answer also says is no panel key.
     */
    @Test
    void everyDateAReadOrAToolAnswerSaysIsInTheHouseForm() throws Exception {
        Pattern unstyled = Pattern.compile(":(datetime|date)((?!style=)[^}])*}");
        Set<String> sentenceDates = new TreeSet<>();
        for (String tag : List.of("en", "nl")) {
            String json = Files.readString(Path.of("src/server/resources/META-INF/microcopy/" + tag + ".json"));
            for (CatalogVariant variant : ShippedCatalogs.parse(json, tag, tag + ".json")) {
                if (unstyled.matcher(variant.getSource()).find()) {
                    String scope = variant.getFilters().stream().filter(filter -> "scope".equals(filter.getName()))
                        .map(filter -> String.valueOf(filter.getValue())).findFirst().orElse("");
                    sentenceDates.add(scope + "." + variant.getKey());
                }
            }
        }
        assertThat(sentenceDates).as("THE ASSERTION: a date said in the sentence form is a panel key's alone; a read's"
                + " or a tool answer's names style=numeric")
            .containsExactlyInAnyOrderElementsOf(PANEL_SENTENCE_DATES);
    }

    /** Every {@code key|filters} pair one locale's catalog declares. */
    private static TreeSet<String> pairsOf(ShippedCatalogs loader, String tag) {
        LocaleChain chain = LocaleChain.ofTags(tag);
        TreeSet<String> pairs = new TreeSet<>();
        for (String key : loader.keysFor(chain)) {
            for (Translation candidate : loader.variants(key, chain).stream().map(Translation::of).toList()) {
                TreeSet<String> filters = new TreeSet<>();
                for (Translation.Filter filter : candidate.getFilters()) {
                    filters.add(filter.getName() + "=" + filter.getValue());
                }
                pairs.add(key + "|" + filters);
            }
        }
        return pairs;
    }
}
