package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Set;

/**
 * Where the accounts that may open a server's served folders come from: every registered source is asked, and the
 * serving state (ServedFolders) is computed from all their answers.
 *
 * AIDEV-NOTE: the file passwords fill it ({@link FilePasswords}: an account per key whose scopes reach a shared
 * folder, its NT hash the key's {@code nt} form, its folders what the key may open). A source whose accounts change
 * calls {@link ServedFolders#accountsChanged}, so the change is in force at once rather than at the next minute's
 * look. Two sources naming one account fail closed: the server's state is not written and the reason is said.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface ServedAccounts {

    /** Every source, by its id. */
    Registry<ServedAccounts> REGISTRY = Registry.autoLoaded(HohenheimIds.id("served_accounts"));

    /** @return its id */
    @NonNull Identifier id();

    /** @return the accounts that may open shared folders of {@code server}, each with the folders it may open */
    @NonNull List<Account> of(@NonNull Row server);

    /**
     * One account that may open served folders.
     *
     * @param name   its sign-in name, of {@link ServedState#ACCOUNT_RULE}
     * @param ntHash the MD4 of its password's UTF-16LE bytes, 32 lowercase hex digits: as secret as the password
     * @param reads  the shared folders it may read, by id
     * @param writes the shared folders it may read and write, by id
     */
    record Account(@NonNull String name, @NonNull String ntHash, @NonNull Set<Integer> reads,
                   @NonNull Set<Integer> writes) {

        public Account {
            if (!name.matches(ServedState.ACCOUNT_RULE)) {
                throw new IllegalArgumentException("not an account name a server takes: " + name);
            }
            if (!ntHash.matches(ServedState.NT_HASH_RULE)) {
                throw new IllegalArgumentException("not an NT hash, for " + name);
            }
            reads = Set.copyOf(reads);
            writes = Set.copyOf(writes);
        }

        @Override
        public @NonNull String toString() {
            return "Account[" + this.name + " reads " + this.reads + " writes " + this.writes + "]";
        }
    }
}
