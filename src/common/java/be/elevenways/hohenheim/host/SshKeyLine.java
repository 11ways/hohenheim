package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One key that opens one account of a server, as its SSH keys tab draws it, every part in the reader's words.
 *
 * @param key     the start of its fingerprint, which is whole in {@code whole}
 * @param limited that it may not do everything, null where it may
 * @param rename  names it or changes its name, null for who may not
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record SshKeyLine(String name, String key, String whole, @Nullable String limited, String account, String added,
                         String used, String from, String count, @Nullable InvokeActionState rename) {
}
