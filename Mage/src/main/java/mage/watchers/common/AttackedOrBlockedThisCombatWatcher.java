package mage.watchers.common;

import mage.MageObjectReference;
import mage.constants.WatcherScope;
import mage.game.Game;
import mage.game.events.GameEvent;
import mage.watchers.Watcher;

import java.util.HashSet;
import java.util.Set;

/**
 * @author LevelX2
 */
@mage.watchers.WatcherEvents({GameEvent.EventType.BEGIN_COMBAT_STEP_PRE,
        GameEvent.EventType.ATTACKER_DECLARED, GameEvent.EventType.BLOCKER_DECLARED})
public class AttackedOrBlockedThisCombatWatcher extends Watcher {

    private final Set<MageObjectReference> attackedThisTurnCreatures = new HashSet<>();
    private final Set<MageObjectReference> blockedThisTurnCreatures = new HashSet<>();

    public AttackedOrBlockedThisCombatWatcher() {
        super(WatcherScope.GAME);
    }

    protected AttackedOrBlockedThisCombatWatcher(final AttackedOrBlockedThisCombatWatcher source) {
        super(source);
        attackedThisTurnCreatures.addAll(source.attackedThisTurnCreatures);
        blockedThisTurnCreatures.addAll(source.blockedThisTurnCreatures);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T extends Watcher> T copy() {
        return getClass() == AttackedOrBlockedThisCombatWatcher.class ? (T) new AttackedOrBlockedThisCombatWatcher(this) : super.copy();
    }

    @Override
    public void watch(GameEvent event, Game game) {
        switch (event.getType()) {
            case BEGIN_COMBAT_STEP_PRE:
                this.attackedThisTurnCreatures.clear();
                this.blockedThisTurnCreatures.clear();
                return;
            case ATTACKER_DECLARED:
                this.attackedThisTurnCreatures.add(new MageObjectReference(event.getSourceId(), game));
                return;
            case BLOCKER_DECLARED:
                this.blockedThisTurnCreatures.add(new MageObjectReference(event.getSourceId(), game));
        }
    }

    public Set<MageObjectReference> getAttackedThisTurnCreatures() {
        return this.attackedThisTurnCreatures;
    }

    public Set<MageObjectReference> getBlockedThisTurnCreatures() {
        return this.blockedThisTurnCreatures;
    }

}
