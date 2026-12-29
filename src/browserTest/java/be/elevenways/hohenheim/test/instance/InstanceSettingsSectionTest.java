package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.source.GitPickerFormEntries;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.StaticSiteKind;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.instance.WorkspaceKind;
import be.elevenways.hohenheim.server.stack.StackServiceKind;
import be.elevenways.hohenheim.server.upstream.kinds.AddressUpstreamKind;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.edit.FormSection;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.forms.common.edit.FormFieldDefaults;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The settings sub-forms fold, and WHAT stays visible is pinned rather than emergent.
 *
 * AIDEV-NOTE: the visible-run assertions are the drift guard these declarations need. A
 * field added to a kind (or to GitSourceSchema, which two kinds host) lands in the
 * unsectioned leading run by default, so it becomes visible on the create form without
 * anybody deciding that. Pinning the run by name makes that decision a failing test
 * instead of a silently longer form.
 */
class InstanceSettingsSectionTest {

    /**
     * AIDEV-NOTE: no server boots in this class, so the {@code @BlastAutoLoad} sentinels
     * that register these field-to-entry derivations must be touched by hand -- an
     * unregistered field class makes {@code deriveSpec} throw by name.
     */
    @BeforeAll
    static void loadFieldDerivations() {
        assertThat(FormFieldDefaults.LOADED).isTrue();
        assertThat(GitPickerFormEntries.LOADED).isTrue();
    }

    /**
     * The names a schema renders OUTSIDE every section, in render order; a field no view offers renders nowhere, so it
     * is in no run (GitSourceSchema.Offer keeps such fields declared).
     */
    private static List<String> visibleRun(Schema schema) {
        List<String> sectioned = new ArrayList<>();
        for (FormSection section : schema.getSections()) {
            sectioned.addAll(section.entryNames());
        }
        FormSpec derived = FieldFormEntryRegistry.INSTANCE.deriveSpec(schema);
        List<String> visible = new ArrayList<>();
        for (Field<?, ?> field : schema.getFields().values()) {
            if (!sectioned.contains(field.getName()) && offeredInSomeView(derived, field.getInputName())) {
                visible.add(field.getName());
            }
        }
        return visible;
    }

    private static boolean offeredInSomeView(FormSpec derived, String name) {
        for (EditView view : EditView.values()) {
            if (derived.forView(view).findEntry(name) != null) {
                return true;
            }
        }
        return false;
    }

    private static List<String> sectionMembers(Schema schema, String id) {
        for (FormSection section : schema.getSections()) {
            if (section.id().equals(id)) {
                return section.entryNames();
            }
        }
        throw new AssertionError("schema declares no section '" + id + "'");
    }

    /**
     * The two git-sourced kinds: a short visible run, and the long tail behind named
     * folds. Step 4 is the falsification -- the sections must SURVIVE derivation, which
     * is the only reason a schema can declare them at all.
     */
    @Test
    void gitSourcedKindsLeadWithTheDecisionsAndFoldTheRest() {

        // 1. A workspace is decided by where the code is, what builds it, what starts it and which port it serves:
        //    seven fields, out of twenty-two, in two open sections (board FO91, App-Configuration).
        assertThat(visibleRun(WorkspaceKind.SETTINGS_SCHEMA))
            .as("step 1: every workspace field belongs to a named section").isEmpty();
        assertThat(sectionMembers(WorkspaceKind.SETTINGS_SCHEMA, HohenheimFormSections.SOURCE))
            .as("step 1: the source section says where the code is and what builds it")
            .containsExactly("repository_url", "provider_id", "repository", "branch", "build_command");
        assertThat(sectionMembers(WorkspaceKind.SETTINGS_SCHEMA, HohenheimFormSections.START))
            .as("step 1: the start section says what starts it and where it listens")
            .containsExactly("start_command", "container_port");

        // 2. And the rest sit in five folds that say what is inside them: previews ride the deployment lane they
        //    belong to (a collapsed bar costs as much height as three folded fields save), and the start order and
        //    wait fold as one "When the server starts" on every app kind.
        assertThat(WorkspaceKind.SETTINGS_SCHEMA.getSections())
            .as("step 2: two open sections, then five named folds, never one 'advanced' drawer")
            .extracting(FormSection::id)
            .containsExactly(HohenheimFormSections.SOURCE, HohenheimFormSections.START,
                HohenheimFormSections.BUILD, HohenheimFormSections.DEPLOYMENT, HohenheimFormSections.RUNTIME,
                HohenheimFormSections.SERVER_START, HohenheimFormSections.BACKUPS);
        assertThat(WorkspaceKind.SETTINGS_SCHEMA.getSections())
            .as("step 2: the decisions are open, everything with a working default starts folded")
            .extracting(FormSection::startsCollapsed)
            .containsExactly(false, false, true, true, true, true, true);
        assertThat(sectionMembers(WorkspaceKind.SETTINGS_SCHEMA, HohenheimFormSections.SERVER_START))
            .as("step 2: where it comes back after its server started folds on its own, as on every app kind")
            .containsExactly(StartOrder.ORDER, StartOrder.WAIT);
        // The reserved memory sits beside its maximum (42977d74d).
        assertThat(sectionMembers(WorkspaceKind.SETTINGS_SCHEMA, HohenheimFormSections.RUNTIME))
            .as("step 2: the runtime fold carries the environment, every ceiling, the console shape and the"
                + " storage pool of an Incus server")
            .containsExactly("home_quota_mb", "environment_variables", "memory_reserved_mb", "memory_limit_mb",
                "shm_size_mb", "cpu_limit", "process_limit", "console_kind", "storage_pool");
        assertThat(sectionMembers(WorkspaceKind.SETTINGS_SCHEMA, HohenheimFormSections.DEPLOYMENT))
            .as("step 2: and the deployment fold owns the preview lane too")
            .containsExactly("auto_deploy", "poll_interval", "webhook_secret",
                "previews_enabled", "preview_branches", "preview_environment_variables");

        // 3. An application's Configuration reads: an open source section (where the code comes from, what it builds
        //    into, deploy-on-push and previews), the variables per lane open beside it, and only what has a working
        //    default folded. Its release builds a Dockerfile or a buildpack, so no build command or build-only
        //    environment is in any section (GitSourceSchema.Offer: declared, offered in no view); its build folder
        //    leads the build fold as the build context (board FO117).
        assertThat(visibleRun(ApplicationKind.SETTINGS_SCHEMA))
            .as("step 3: every application field belongs to a named section").isEmpty();
        assertThat(ApplicationKind.SETTINGS_SCHEMA.getSections()).extracting(FormSection::id)
            .as("step 3: source and variables lead, the folds follow")
            .containsExactly(HohenheimFormSections.SOURCE, HohenheimFormSections.VARIABLES,
                HohenheimFormSections.BUILD, HohenheimFormSections.DEPLOYMENT, HohenheimFormSections.RUNTIME,
                HohenheimFormSections.SERVER_START, HohenheimFormSections.BACKUPS, HohenheimFormSections.SANDBOXES);
        assertThat(ApplicationKind.SETTINGS_SCHEMA.getSections()).extracting(FormSection::startsCollapsed)
            .as("step 3: the two decisions are open, the rest folded")
            .containsExactly(false, false, true, true, true, true, true, true);
        assertThat(sectionMembers(ApplicationKind.SETTINGS_SCHEMA, HohenheimFormSections.SOURCE))
            .as("step 3: the source section carries the repository, the builder, the artifact and deploy-on-push")
            .containsExactly("repository_url", "provider_id", "repository", "branch", "builder", "image", "tag",
                "container_port", "auto_deploy", "previews_enabled", "preview_branches");
        assertThat(sectionMembers(ApplicationKind.SETTINGS_SCHEMA, HohenheimFormSections.VARIABLES))
            .as("step 3: the variables per lane: running, previews only")
            .containsExactly("environment_variables", "preview_environment_variables");
        assertThat(sectionMembers(ApplicationKind.SETTINGS_SCHEMA, HohenheimFormSections.BUILD))
            .as("step 3: the build fold leads with the build folder")
            .containsExactly("build_directory", "dockerfile", "build_arguments", "build_timeout", "shallow_clone",
                "submodules");
        assertThat(sectionMembers(ApplicationKind.SETTINGS_SCHEMA, HohenheimFormSections.DEPLOYMENT))
            .as("step 3: and the deployment fold keeps the webhook secret, the release gate, what runs around a"
                + " deploy and retention")
            .containsExactly("webhook_secret", "poll_interval", "health_path", "pre_deploy_command",
                "pre_deploy_timeout", "drain_seconds", "keep_releases");
        assertThat(sectionMembers(ApplicationKind.SETTINGS_SCHEMA, HohenheimFormSections.SANDBOXES))
            .as("step 3: the sandbox fold holds what the app asks, then what an operator allows it, its computers'"
                + " and shared folders' allowances included")
            .containsExactly("sandboxes", "sandbox_memory_mb", "sandbox_images", "sandboxes_allowed",
                "sandbox_memory_allowed_mb", "computers_allowed", "computer_memory_allowed_mb",
                "computer_disk_allowed_gb", "computer_disk_largest_gb", "computer_images_allowed",
                "sandbox_networks_allowed", "folder_allowed_mb", "folder_largest_mb");
        assertThat(sectionMembers(ApplicationKind.SETTINGS_SCHEMA, HohenheimFormSections.RUNTIME))
            .as("step 3: the runtime fold holds its limits, its shared memory beside its memory as a container's")
            .containsExactly("memory_reserved_mb", "memory_limit_mb", "shm_size_mb", "cpu_limit", "process_limit",
                "console_kind", "command", "workdir", "runs_as_own_user");

        // 4. FALSIFICATION: a schema-declared section that does not survive derivation
        //    folds nothing, because the rendered form is built from the DERIVED spec.
        FormSpec derived = FieldFormEntryRegistry.INSTANCE.deriveSpec(WorkspaceKind.SETTINGS_SCHEMA);
        assertThat(derived.sections()).extracting(FormSection::id)
            .as("step 4: the derived spec carries every declared section")
            .containsExactly(HohenheimFormSections.SOURCE, HohenheimFormSections.START,
                HohenheimFormSections.BUILD, HohenheimFormSections.DEPLOYMENT, HohenheimFormSections.RUNTIME,
                HohenheimFormSections.SERVER_START, HohenheimFormSections.BACKUPS);
        assertThat(derived.sectionOf("memory_limit_mb"))
            .as("step 4: and each member resolves to its section")
            .isNotNull()
            .extracting(FormSection::id).isEqualTo(HohenheimFormSections.RUNTIME);
        assertThat(derived.sectionOf("repository_url"))
            .as("step 4: an open decision resolves to its open section")
            .isNotNull()
            .extracting(FormSection::id).isEqualTo(HohenheimFormSections.SOURCE);
    }

    /** The other kinds fold what has a working default and keep what a person decides. */
    @Test
    void everyOtherSettingsFormKeepsItsDecisionsVisible() {

        // 1. A raw container: the image, the command and what it carries stay; HOW the
        //    port is published and what it may consume fold. Its volumes are rows of its own (the Volumes tab).
        assertThat(visibleRun(DockerContainerKind.SETTINGS_SCHEMA))
            .containsExactly("image", "tag", "command", "container_port",
                "environment_variables");
        assertThat(sectionMembers(DockerContainerKind.SETTINGS_SCHEMA, HohenheimFormSections.PORTS))
            .containsExactly("port_protocol", "port_exposure", "host_port", "published_ports", "srv_service");
        assertThat(sectionMembers(DockerContainerKind.SETTINGS_SCHEMA, HohenheimFormSections.RUNTIME))
            .as("the console shape, the Play page, the game package, how it stops and the capabilities beyond its"
                + " hardening have defaults, so they fold, as a stack service's do")
            .containsExactly("console_kind", "play_page", "game_package", "stop_command", "stop_grace_seconds",
                "capabilities");

        // 2. A system container adds the privilege declaration, whether containers run inside it, the storage pool
        //    its disk is made on and whether it has user numbers of its own to that visible run -- a security or
        //    placement decision is never folded away. How it is attached to the network and who on that network may
        //    reach it fold, as the VM's. An imported one's name server is a choice made once, before its first start.
        assertThat(visibleRun(SystemContainerKind.SETTINGS_SCHEMA))
            .containsExactly("image", "image_origin", "environment_variables", "privileged", "nesting", "storage_pool",
                "isolated_ids", "name_server");
        assertThat(sectionMembers(SystemContainerKind.SETTINGS_SCHEMA, HohenheimFormSections.NETWORK))
            .containsExactly("network_mode", "mac_address", "only_listed", "listed_ports");
        assertThat(sectionMembers(SystemContainerKind.SETTINGS_SCHEMA, HohenheimFormSections.LIMITS))
            .as("its swap sits beside its memory, as a Proxmox container's does, and its process limit after them")
            .containsExactly("memory_reserved_mb", "memory_limit_mb", "swap_limit_mb", "cpu_limit", "root_disk_gb",
                "network_limit_mbit", "process_limit");
        assertThat(sectionMembers(DockerContainerKind.SETTINGS_SCHEMA, HohenheimFormSections.LIMITS))
            .as("and a container's, Docker's --memory-swap, and its shared memory beside its memory")
            .containsExactly("memory_reserved_mb", "memory_limit_mb", "swap_limit_mb", "shm_size_mb", "cpu_limit",
                "process_limit");
        for (Schema app : List.of(DockerContainerKind.SETTINGS_SCHEMA, SystemContainerKind.SETTINGS_SCHEMA,
                VmKind.SETTINGS_SCHEMA, StaticSiteKind.SETTINGS_SCHEMA)) {
            assertThat(sectionMembers(app, HohenheimFormSections.SERVER_START))
                .as("every app kind folds its start order and wait the same way")
                .containsExactly(StartOrder.ORDER, StartOrder.WAIT);
        }

        // 3. A VM is SIZED when it is created, so the ceilings stay visible there and
        //    only the guest half folds -- the same fields, the opposite call, because
        //    the question the kind asks is different.
        assertThat(visibleRun(VmKind.SETTINGS_SCHEMA))
            .containsExactly("image", "memory_limit_mb", "memory_reserved_mb", "cpu_limit", "root_disk_gb",
                "network_limit_mbit", "image_origin", "storage_pool");
        assertThat(sectionMembers(VmKind.SETTINGS_SCHEMA, HohenheimFormSections.GUEST))
            .containsExactly("cloud_init", "secure_boot", "guest_agent", "legacy_bios", "tpm", "guest_drivers",
                "guest_system");
        assertThat(sectionMembers(VmKind.SETTINGS_SCHEMA, HohenheimFormSections.NETWORK))
            .containsExactly("network_mode", "mac_address", "only_listed", "listed_ports");

        // 4. The generated kinds keep the machine-written handles out of the way, a release's in its read alone: a
        //    fact the release engine records is no setting a create or an edit offers (SM2, a template's form typed
        //    them).
        assertThat(visibleRun(DatabaseContainerKind.SETTINGS_SCHEMA))
            .containsExactly("engine", "image", "ephemeral");
        List<String> recorded = sectionMembers(ReleaseKind.SETTINGS_SCHEMA, HohenheimFormSections.MANAGED);
        assertThat(recorded)
            .as("a release's machine-written handles, the user number its application runs as among them")
            .containsExactly("built_image_id", "image_ref", "source_fingerprint", "file_secret_digests", "run_user",
                "config_file_digests", "certificate_expiries", "build_identity", "device_files", "artifact_path",
                "runtime_image_base", "source_marks");
        FormSpec release = FieldFormEntryRegistry.INSTANCE.deriveSpec(ReleaseKind.SETTINGS_SCHEMA);
        assertThat(recorded.stream().filter(name -> release.forView(EditView.CREATE).findEntry(name) != null
                || release.forView(EditView.EDIT).findEntry(name) != null
                || release.forView(EditView.DETAIL).findEntry(name) == null).toList())
            .as("each in the read, none in a create or an edit").isEmpty();
        assertThat(sectionMembers(StackServiceKind.SETTINGS_SCHEMA, HohenheimFormSections.MANAGED))
            .containsExactly("stack_network", "service_name", "stack_id");
        assertThat(visibleRun(StackServiceKind.SETTINGS_SCHEMA))
            .containsExactly("image", "command", "environment_variables", "volumes", "published_ports");

        // 5. And the upstream that carries ten knobs leads with the five that name the
        //    destination.
        assertThat(visibleRun(AddressUpstreamKind.SETTINGS_SCHEMA))
            .containsExactly("forward_scheme", "forward_host", "forward_port", "more_backends", "socket");
    }

    /**
     * The declaration refusals, falsified one by one: each of the three ways to get a
     * section wrong throws where it is WRITTEN, not at the form that would have rendered
     * it -- which is the whole reason these declarations are safe to edit.
     */
    @Test
    void aWrongSectionDeclarationIsRefusedWhereItIsWritten() {
        assertThatThrownBy(() -> schemaWith("alpha", "beta")
                .addSection(FormSection.of("s", "s", "gamma")))
            .as("step 1: a member the schema does not declare")
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("gamma")
            .hasMessageContaining("schema");

        assertThatThrownBy(() -> schemaWith("alpha", "beta")
                .addSection(FormSection.of("s", "s", "alpha"))
                .addSection(FormSection.of("t", "t", "alpha")))
            .as("step 2: a member two sections both claim")
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("alpha");

        assertThatThrownBy(() -> schemaWith("alpha", "beta")
                .addSection(FormSection.of("s", "s", "alpha"))
                .addSection(FormSection.of("s", "s", "beta")))
            .as("step 3: a duplicate section id")
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("duplicate section id");

        // 4. The control: the same declaration spelled correctly is accepted.
        Schema good = schemaWith("alpha", "beta");
        good.addSection(FormSection.of("s", "s", "beta"));
        assertThat(good.getSections()).as("step 4: the control declaration stands").hasSize(1);
    }

    private static Schema schemaWith(String... names) {
        Schema schema = new Schema();
        for (String name : names) {
            schema.addField(StringField.builder().name(name).build());
        }
        return schema;
    }

    /**
     * poll_interval is offered again now the scheduled check reads it: every view of both source kinds carries it,
     * defaulting to five minutes for a new source.
     */
    @Test
    void thePollIntervalIsOfferedWhereverASourceIsEdited() {
        for (Schema schema : List.of(WorkspaceKind.SETTINGS_SCHEMA, ApplicationKind.SETTINGS_SCHEMA)) {
            // 1. Declared, and carried by the coercion spec.
            FormSpec derived = FieldFormEntryRegistry.INSTANCE.deriveSpec(schema);
            assertThat(derived.findEntry(GitSourceSchema.POLL_INTERVAL))
                .as("step 1: the coercion spec carries poll_interval").isNotNull();

            // 2. Every view renders it.
            for (EditView view : EditView.values()) {
                assertThat(derived.forView(view).findEntry(GitSourceSchema.POLL_INTERVAL))
                    .as("step 2: the %s view offers poll_interval", view).isNotNull();
            }
            assertThat(schema.getFields().get(GitSourceSchema.POLL_INTERVAL).getDefaultValue())
                .as("step 2: a new source asks every five minutes").isEqualTo(300);
        }

        // 3. keep_releases is retired: the engine keeps exactly one rollback target whatever it said. And a
        //    workspace keeps its preview fields declared but offers none: the preview lane builds applications only.
        FormSpec workspace = FieldFormEntryRegistry.INSTANCE.deriveSpec(WorkspaceKind.SETTINGS_SCHEMA);
        for (String preview : GitSourceSchema.PREVIEWS) {
            assertThat(workspace.findEntry(preview)).as("step 3: a workspace still declares %s", preview).isNotNull();
            for (EditView view : EditView.values()) {
                assertThat(workspace.forView(view).findEntry(preview))
                    .as("step 3: the workspace %s view offers no %s", view, preview).isNull();
            }
        }
        assertThat(FieldFormEntryRegistry.INSTANCE.deriveSpec(ApplicationKind.SETTINGS_SCHEMA)
                .forView(EditView.EDIT).findEntry(GitSourceSchema.PREVIEWS_ENABLED))
            .as("step 3: while an application still offers its previews").isNotNull();
        FormSpec application = FieldFormEntryRegistry.INSTANCE.deriveSpec(ApplicationKind.SETTINGS_SCHEMA);
        assertThat(application.findEntry(ApplicationKind.KEEP_RELEASES.getName()))
            .as("step 3: the coercion spec still carries keep_releases").isNotNull();
        for (EditView view : EditView.values()) {
            assertThat(application.forView(view).findEntry(ApplicationKind.KEEP_RELEASES.getName()))
                .as("step 3: the %s view offers no keep_releases", view).isNull();
        }
    }
}
