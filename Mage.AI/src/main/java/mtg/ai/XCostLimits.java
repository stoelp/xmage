package mtg.ai;

import java.util.UUID;
import mage.ConditionalMana;
import mage.abilities.Ability;
import mage.abilities.costs.mana.*;
import mage.abilities.costs.common.WaterbendXCost;
import mage.abilities.mana.ManaOptions;
import mage.constants.AsThoughEffectType;
import mage.game.Game;

/** Bound announced mana X using the engine's playable-mana and cost models.
 * This is a decision-menu bound, not a replacement for actual cost payment.
 */
final class XCostLimits {
    static int maximum(UUID playerId, int min, int max, Game game, Ability source, boolean mana) {
        if (!mana || source == null || min >= max) return max;
        VariableManaCost variable = null;
        for (var cost : source.getManaCostsToPay()) {
            if (cost instanceof VariableManaCost x && !x.isPaid()) {
                if (variable != null) return max;
                variable = x;
            }
        }
        // Waterbending pays with permanents as well as mana, not the mana model below.
        if (variable == null || variable instanceof WaterbendXCost) return max;
        Game probe = game.createSimulationForPlayableCalc();
        ManaOptions available = probe.getPlayer(playerId).getManaAvailable(probe);
        int limit = Math.min(max, Integer.MAX_VALUE / Math.max(1, variable.getXInstancesCount()));
        int low = min;
        int high = min;
        // Exponential bracketing avoids constructing huge colored-X costs for an unbounded prompt.
        while (high < limit) {
            int next = (int)Math.min((long)limit, Math.max((long)high + 1, (long)high * 2));
            if (!payable(playerId, next, probe, source, variable, available)) {
                high = next;
                break;
            }
            low = high = next;
        }
        while ((long)high - low > 1) {
            int mid = low + (high - low) / 2;
            if (payable(playerId, mid, probe, source, variable, available)) low = mid;
            else high = mid;
        }
        return Math.max(min, low);
    }

    private static boolean payable(UUID playerId, int x, Game game, Ability original,
                                   VariableManaCost variable, ManaOptions available) {
        Game probe = game.createSimulationForPlayableCalc();
        Ability source = original.copy();
        int amount = x * variable.getXInstancesCount();
        var filter = variable.getFilter();
        String cost;
        if (filter == null || filter.isGeneric()) cost = "{" + amount + "}";
        else {
            String symbol = filter.isBlack() ? (filter.isRed() ? "B/R" : "B")
                    : filter.isRed() ? "R" : filter.isBlue() ? "U" : filter.isGreen() ? "G" : "W";
            cost = ("{" + symbol + "}").repeat(amount);
        }
        source.addManaCostsToPay(new ManaCostsImpl<>(cost));
        source.getManaCostsToPay().setX(x, amount);
        source.setCostsTag("X", x);
        probe.getContinuousEffects().costModification(source, probe);
        source.getManaCostsToPay().removeIf(item -> item instanceof VariableManaCost);
        var player = probe.getPlayer(playerId);
        boolean asThough = !probe.getContinuousEffects().asThough(source.getSourceId(),
                AsThoughEffectType.SPEND_OTHER_MANA, source, playerId, probe).isEmpty();
        var options = source.getManaCostsToPay().getOptions(player.canPayLifeCost(source));
        if (options.isEmpty()) return true;
        for (var needed : options) {
            if (needed.count() == 0) return true;
            for (var pool : available) {
                if (pool instanceof ConditionalMana conditional
                        && !conditional.apply(source, probe, playerId, source.getManaCosts())) continue;
                if (asThough ? needed.count() <= pool.count() : needed.enough(pool)) return true;
            }
        }
        return false;
    }
}
