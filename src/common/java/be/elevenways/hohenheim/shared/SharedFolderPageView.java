package be.elevenways.hohenheim.shared;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A shared folder's one page (board FO153 screens 3 and 5, FO183 screen 2): where it lives, what it holds and the room
 * left, the apps using it with where it is inside each and whether each may write, whose its files are, and how the
 * reader opens it from his computers.
 *
 * @param livesOn    the storage area it lives on, or the other machine's folder, in words
 * @param holds      what it holds as last measured, "Not measured" where its area cannot say
 * @param roomLeft   the room left under its size limit, or of its area for one without a limit
 * @param group      the line saying whose its files are: the group its writers share, or the other machine's; null
 *                   for a folder of this server whose row holds no group
 * @param away       the warning that the other machine's folder is away, null while it is there or on this server
 * @param awayDetail what that means for its apps, null with no warning
 * @param computers  where a computer opens a folder on another machine, null for one on this server
 * @param seen       when Hohenheim last looked at a folder on another machine and what that look knew, null for one
 *                   on this server
 * @param refused    why the last mount or ticket of a folder on another machine was refused, null for none
 * @param manages    whether the reader manages its server: only he reads where it lives, its apps and its group
 * @param fromComputers how the reader opens a folder of its server's own storage from his computers, null for one on
 *                      another machine
 * @param madePassword the file password just made, shown this once; null on every other render
 * @param repaired   when its access was last repaired and what that changed, null while it never was or for a reader
 *                   who does not manage its server (Repair access)
 * @param kept       that what is made in it takes its access and when it last put something right by itself, null
 *                   for a folder on another machine or a reader who does not manage its server
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record SharedFolderPageView(@NonNull Microcopy livesOn, @NonNull Microcopy holds, @NonNull Microcopy roomLeft,
                                   @NonNull List<Use> uses, @Nullable Microcopy group, @Nullable Microcopy away,
                                   @Nullable Microcopy awayDetail, @Nullable Microcopy computers,
                                   @Nullable Microcopy seen, @Nullable Microcopy refused, boolean manages,
                                   @Nullable FromComputers fromComputers, @Nullable MadePassword madePassword,
                                   @Nullable Microcopy repaired, @Nullable Microcopy kept) {

    /**
     * One app using it.
     *
     * @param href     the app's page, empty for a reader who does not open it
     * @param inside   where the folder is inside the app
     * @param access   "May read" or "Read and write"
     * @param waits    what the running app gets at its next restart (the folder, or losing it), null for nothing
     * @param takeAway its Take away, null for a reader offered none or a folder already taken away
     * @param restart  the app's own Restart while a change waits for it, null otherwise
     */
    @HawkeyeClass
    public record Use(@NonNull String key, @NonNull String app, @NonNull String href, @NonNull String inside,
                      @NonNull Microcopy access, @Nullable Microcopy waits, @Nullable InvokeActionState takeAway,
                      @Nullable InvokeActionState restart) {
    }

    /**
     * "From your computers" (FO183 screen 2): a line per place it answers, then how the reader signs in and who may
     * open it.
     *
     * @param ways         where it answers, in the order a person meets them
     * @param notServed    that its server does not serve it to computers yet, null while it does
     * @param serverLink   the words of the link to its server's page, where that is switched on
     * @param serverHref   its server's page, where that is switched on; empty for a reader who does not open it
     * @param notBySftp    that SFTP is off, so it is not opened from anywhere; null while SFTP is on
     * @param sftpHref     the page of the server Hohenheim runs on, where SFTP is switched on; empty for a reader who
     *                     does not open it
     * @param sftpLink     the words of the link to that page
     * @param signIn       how the reader signs in
     * @param makePassword the reader's Make a file password, null when he is offered none
     * @param passwords    each of the reader's own file passwords that opens it, by its SMB name, and those that cannot
     *                     be used for SMB
     * @param mayOpen      who may open it
     * @param share        its Share, null for a reader offered none
     * @param nfs          what is opened of it by NFS, null for a reader it says nothing of it
     */
    @HawkeyeClass
    public record FromComputers(@NonNull List<Way> ways, @Nullable Microcopy notServed, @NonNull String serverHref,
                                @NonNull Microcopy serverLink, @Nullable Microcopy notBySftp, @NonNull String sftpHref,
                                @NonNull Microcopy sftpLink, @NonNull Microcopy signIn,
                                @Nullable InvokeActionState makePassword, @NonNull List<Microcopy> passwords,
                                @NonNull Microcopy mayOpen, @Nullable InvokeActionState share,
                                @Nullable Nfs nfs) {
    }

    /**
     * What a folder is opened to by NFS, for whoever manages its server.
     *
     * @param open      its Open it by NFS, null while its server does not serve its folders
     * @param openings  each opening with its Close
     * @param left      that a folder with no opening is still open there, null where it is not
     * @param forgets   when what a computer holds of it stays good from, null where it does already
     * @param computers the computers that used it lately, as its server last said
     * @param lead      what that list holds and when its server said so, null while it was not asked yet
     */
    @HawkeyeClass
    public record Nfs(@Nullable InvokeActionState open, @NonNull List<NfsOpening> openings, @Nullable Microcopy left,
                      @Nullable Microcopy forgets, @NonNull List<NfsComputer> computers, @Nullable Microcopy lead) {
    }

    /**
     * One opening by NFS.
     *
     * @param place   "By NFS, from 192.168.179.13"
     * @param address how those computers name the folder, empty while it is not open there now
     * @param after   what they may, or why it is not open now
     * @param close   its Close, null for a reader offered none
     */
    @HawkeyeClass
    public record NfsOpening(@NonNull String key, @NonNull Microcopy place, @NonNull String address,
                             @NonNull Microcopy after, @Nullable InvokeActionState close) {
    }

    /**
     * One computer that used the folder by NFS.
     *
     * @param name    what it calls itself, empty where it says none
     * @param address its address
     * @param since   when it connected
     */
    @HawkeyeClass
    public record NfsComputer(@NonNull String key, @NonNull String name, @NonNull String address,
                              @NonNull Microcopy since) {
    }

    /**
     * One place it answers.
     *
     * @param place   where, in words ("On the local network")
     * @param address the address typed there
     * @param joined  the word between the address and {@code also}, null for a line with no second address
     * @param also    the same address as another program spells it, null for none
     * @param after   what follows the second address, null for none
     * @param byAddress the same place by the server's address rather than its name, said last; null for none
     */
    @HawkeyeClass
    public record Way(@NonNull String key, @NonNull Microcopy place, @NonNull String address,
                      @Nullable Microcopy joined, @Nullable String also, @Nullable Microcopy after,
                      @Nullable String byAddress) {
    }

    /**
     * A file password at the one moment it is shown (FO183 screen 3).
     *
     * @param title    "File password for laptop"
     * @param may      what it may do: "Read" or "Read and write"
     * @param type     what the computer asks and what to type
     * @param name     the name it signs in with over SMB
     * @param password the password itself
     * @param warning  that it is shown this once
     * @param after    that the name is shown again and the password never
     */
    @HawkeyeClass
    public record MadePassword(@NonNull Microcopy title, @NonNull Microcopy may, @NonNull Microcopy type,
                               @NonNull String name, @NonNull String password, @NonNull Microcopy warning,
                               @NonNull Microcopy after) {
    }
}
