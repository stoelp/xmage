package mage.watchers;

import mage.game.events.GameEvent;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Audited no-op events may be skipped. Deliberately NOT inherited: a subclass
 * overriding watch must declare its own complete subscription or receive all events.
 * Reset is independent of event subscriptions and is always dispatched. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface WatcherEvents {
    GameEvent.EventType[] value();
}
