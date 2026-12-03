package mtg.ai;

import java.util.Set;
import mage.abilities.common.SimpleStaticAbility;
import mage.abilities.effects.keyword.FinalityCounterEffect;
import mage.abilities.effects.keyword.ShieldCounterEffect;
import mage.abilities.effects.keyword.StunCounterEffect;
import mage.constants.Zone;
import org.apache.log4j.Level;
import org.apache.log4j.spi.Filter;
import org.apache.log4j.spi.LoggingEvent;

/** XMage compatibility: game-wide counter rules intentionally have no source. */
final class NativeLogFilter extends Filter {
    // GameImpl installs these as SimpleStaticAbility(Zone.ALL, effect), with
    // no card/source. ContinuousEffects.getControllerOfSourceId nevertheless
    // warns for each one whenever it scans replacement effects. Do not invent
    // source IDs or disable this logger: other missing-source warnings matter.
    private static final Set<String> GLOBAL_COUNTER_WARNINGS=Set.of(
        "Ability without sourceId:"+new SimpleStaticAbility(Zone.ALL,new ShieldCounterEffect()).getRule(),
        "Ability without sourceId:"+new SimpleStaticAbility(Zone.ALL,new StunCounterEffect()).getRule(),
        "Ability without sourceId:"+new SimpleStaticAbility(Zone.ALL,new FinalityCounterEffect()).getRule());

    @Override public int decide(LoggingEvent event) {
        if(Level.WARN.equals(event.getLevel())
                && "mage.abilities.effects.ContinuousEffects".equals(event.getLoggerName())
                && event.getThrowableInformation()==null
                && event.getMessage() instanceof String message && GLOBAL_COUNTER_WARNINGS.contains(message))
            return DENY;
        return NEUTRAL;
    }
}
