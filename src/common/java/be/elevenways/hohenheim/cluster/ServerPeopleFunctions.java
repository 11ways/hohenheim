package be.elevenways.hohenheim.cluster;

import be.elevenways.hawkeye.common.annotation.Arg;
import be.elevenways.hawkeye.common.annotation.ClientCopy;
import be.elevenways.hawkeye.common.annotation.HawkeyeFunction;
import be.elevenways.zenit.cms.common.render.action.ActionState.ConfirmationState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Template bridge of the card of who sees a linked server (namespace {@code ServerPeople}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerPeopleFunctions {

    private ServerPeopleFunctions() {
    }

    /** @see ServerPeopleCard#picked */
    @HawkeyeFunction(
        name = "picked",
        namespace = "ServerPeople",
        description = "The people listed before and those a picker holds, each once, without who is on the card already",
        returnType = List.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "card", type = ServerPeopleCard.class, required = true, expectsReference = false),
            @Arg(name = "listed", type = List.class, required = true, expectsReference = false),
            @Arg(name = "picking", type = List.class, required = true, expectsReference = false)
        }
    )
    public static @NonNull List<ServerPeopleCard.Person> picked(@NonNull ServerPeopleCard card,
                                                                @NonNull List<ServerPeopleCard.Person> listed,
                                                                @NonNull List<Map<String, Object>> picking) {
        return card.picked(listed, picking);
    }

    /** @see ServerPeopleCard#question */
    @HawkeyeFunction(
        name = "question",
        namespace = "ServerPeople",
        description = "What a choice of who sees the server asks before it is posted, null for the choice that stands",
        returnType = ConfirmationState.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "card", type = ServerPeopleCard.class, required = true, expectsReference = false),
            @Arg(name = "choice", type = String.class, required = true, expectsReference = false),
            @Arg(name = "added", type = List.class, required = true, expectsReference = false)
        }
    )
    @ClientCopy(ServerPeopleWords.class)
    public static @Nullable ConfirmationState question(@NonNull ServerPeopleCard card, @NonNull String choice,
                                                       @NonNull List<ServerPeopleCard.Person> added) {
        return card.question(choice, added);
    }
}
