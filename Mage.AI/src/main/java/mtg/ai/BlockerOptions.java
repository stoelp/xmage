package mtg.ai;

import java.util.*;
import mage.game.Game;
import mage.target.common.TargetAttackingCreature;

/** Mirrors HumanPlayer's second-stage blocker target check at the first-stage menu. */
final class BlockerOptions {
    static List<UUID> selectable(Game game,UUID actor,Collection<UUID> offered) {
        if(offered.isEmpty()) return List.of();
        var attackers=new TargetAttackingCreature().possibleTargets(actor,null,game);
        var groups=attackers.stream().map(game.getCombat()::findGroup).filter(Objects::nonNull).distinct().toList();
        return offered.stream().filter(id -> {
            var blocker=game.getPermanent(id);
            return blocker!=null && groups.stream().anyMatch(group -> group.canBlock(blocker,game));
        }).toList();
    }
}
