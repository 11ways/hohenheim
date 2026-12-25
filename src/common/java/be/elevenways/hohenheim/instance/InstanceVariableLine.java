package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.common.routing.RouteTarget;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One name of an app's environment, as its Variables tab lists it: a variable of the app, or a name its settings hold.
 *
 * @param at         what tells this line from every other of the list: a variable and a setting may share a name
 * @param key        the name the app finds it under
 * @param kind       plain or secret, in the reader's language
 * @param secret     whether it is a secret
 * @param value      a plain variable's value; null for one that is never shown
 * @param settings   the app's settings, where the name is set and changed; null for a variable
 * @param overridden whether a variable of the same name counts instead of this setting
 * @param byItself   whether Hohenheim wrote it, so nobody changes it
 * @param given      what Hohenheim gives the app beside its variables, in the reader's words; null for every other line
 * @param change     the change as this reader is offered it, null for none
 * @param remove     the removal as this reader is offered it, null for none
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record InstanceVariableLine(String at, String key, String kind, boolean secret, @Nullable String value,
                                   @Nullable RouteTarget settings, boolean overridden, boolean byItself,
                                   @Nullable String given,
                                   @Nullable InvokeActionState change, @Nullable InvokeActionState remove) {
}
