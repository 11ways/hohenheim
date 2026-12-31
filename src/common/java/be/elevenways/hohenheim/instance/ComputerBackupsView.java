package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.host.SystemCard;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.common.live.Live;
import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * The page of a place one computer backs up into: how full it is, what is safe about it, what arrived, and its key.
 *
 * @param facts       its last backup, when its page warns, and who connected it
 * @param silent      that no backup arrived for too long, null while that is not so
 * @param silentSince when the last one arrived, beside {@code silent}
 * @param connect     the press that gives the place a computer's key, null while it has one or the reader may not
 * @param line        makes the line that connects a computer, null for a reader who may not
 * @param connecting  how far the computer is that is being connected, null while none is
 * @param reachable   whether this Hohenheim has an address a line can name
 * @param proof       what the form carries for the dialog it stands in for: the card says what a dialog would
 * @param fresh       whether no computer was ever connected and this reader may connect one: the page is that alone
 * @param replace     where a page with that press is for a place that has a key, null for a reader who may not
 * @param lost        ends its key, null while it has none or the reader may not
 * @param name        the computer's
 * @param usedPercent of its size limit, null while nothing was measured
 * @param used        what it holds of its limit, in words
 * @param safe        how safe the backups are, a sentence each
 * @param arrived     the connections that brought something or were turned away, newest first
 * @param address     what Borg on the computer is given
 * @param overHttps   the lines that bring Borg in over the panel's own HTTPS port, null while that is no way in
 * @param hostKey     the fingerprint of Hohenheim's own SSH key, null while it has none
 * @param key         the fingerprint of the computer's key, null while no key opens the place
 * @param keyNote     what the key opens, or that none does
 * @param care        what Hohenheim keeps watch of in it, and what can be done about that
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ComputerBackupsView(@NonNull List<WidgetFact> facts, @Nullable Microcopy silent,
                                  @Nullable Microcopy silentSince, @Nullable InvokeActionState connect,
                                  @Nullable InvokeActionState line, @Nullable Live<ComputerConnecting> connecting,
                                  boolean reachable,
                                  SystemCard.@NonNull Proof proof, boolean fresh,
                                  @Nullable String replace, @Nullable InvokeActionState lost, @NonNull String name,
                                  @Nullable Integer usedPercent, @NonNull Microcopy used,
                                  @NonNull List<Microcopy> safe, @NonNull List<ComputerBackupLine> arrived,
                                  @NonNull String address, @Nullable String overHttps, @Nullable String hostKey,
                                  @Nullable String key,
                                  @NonNull Microcopy keyNote, @NonNull ComputerCareView care) {
}
