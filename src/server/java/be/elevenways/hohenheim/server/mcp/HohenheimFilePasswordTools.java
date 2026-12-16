package be.elevenways.hohenheim.server.mcp;

import be.elevenways.hohenheim.server.cms.ServedFolderScreens;
import be.elevenways.hohenheim.server.files.FilePasswords;
import be.elevenways.zenit.ai.server.mcp.host.McpCodeTool;
import be.elevenways.zenit.ai.server.mcp.host.McpHostTool;
import be.elevenways.zenit.ai.server.mcp.host.McpResponse;
import be.elevenways.zenit.ai.server.mcp.host.McpToolContext;
import be.elevenways.zenit.auth.ApiKeyShownOnce;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Hohenheim's tool making a file password (FO183 screen 3); {@link HohenheimTools} offers it beside its own.
 *
 * AIDEV-NOTE: a declaration only: the operation is the folder page's Make a file password, which parks the password
 * for the maker's account as zenit-auth parks a key a tool made, so the answer names the SMB sign-in and where the
 * password waits, never the password. Called through a key it makes none (a key never makes a key carrying access to
 * records): the operation refuses, naming the folder's page where its person makes one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class HohenheimFilePasswordTools {

    /** The argument naming the shared folder the password is made on. */
    static final String FOLDER = "folder";

    private HohenheimFilePasswordTools() {
    }

    /** @return every tool of this class, in the order an assistant is offered them */
    static @NonNull List<McpHostTool> declared() {
        McpHostTool make = McpCodeTool.builder("file_password_make",
                HohenheimTools.words("mcp_tool_file_password_make"), HohenheimTools.writes())
            .subject(FOLDER, HohenheimTools.words("mcp_code_file_password_make"))
            .route(ServedFolderScreens.MAKE_PASSWORD, HohenheimFilePasswordTools::made)
            .build();
        return List.of(make);
    }

    /** The SMB name the password signs in with, and where and until when its password waits. */
    private static @NonNull McpResponse made(@NonNull McpToolContext context, @Nullable ApiKeyShownOnce made) {
        ApiKeyShownOnce key = Objects.requireNonNull(made, "a made file password");
        return McpResponse.create().line(context.access().text(HohenheimTools.words("mcp_file_password_made")
            .withArg("name", FilePasswords.accountName(key.prefix())).withArg("person", key.shownTo())
            .withArg("until", key.shownUntil())));
    }
}
