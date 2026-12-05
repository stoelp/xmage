package mtg.ai;

import java.util.*;
import mage.abilities.ActivatedAbility;
import mage.abilities.costs.common.PayLifeCost;
import mage.abilities.costs.common.SacrificeSourceCost;
import mage.abilities.costs.common.TapSourceCost;
import mage.abilities.effects.mana.AddConditionalColorlessManaEffect;
import mage.abilities.effects.mana.AddManaOfAnyColorEffect;
import mage.abilities.effects.mana.BasicManaEffect;
import mage.constants.ManaType;
import mage.game.Game;

/** A conservative resource order for ordinary mana payments of the same cast. */
record PaymentResources(int life, Set<UUID> hand, Map<UUID, PermanentResource> permanents,
                        Map<Floating, Integer> pool) {
    record PermanentResource(boolean untapped, List<String> mana, Map<String, Integer> counters) {}
    record Floating(UUID source, ManaType color, mage.constants.Duration duration, boolean flag) {}
    private static final Set<Class<?>> COSTS = Set.of(TapSourceCost.class, SacrificeSourceCost.class, PayLifeCost.class);
    private static final Set<Class<?>> EFFECTS = Set.of(BasicManaEffect.class, AddManaOfAnyColorEffect.class,
            AddConditionalColorlessManaEffect.class);

    static boolean ordinaryActivation(ActivatedAbility ability, Game game) {
        return ability.isManaAbility() && ability.getManaCosts().isEmpty()
                && game.getPermanent(ability.getSourceId()) != null
                && !ability.getCosts().isEmpty() && ability.getCosts().stream().allMatch(c -> COSTS.contains(c.getClass()))
                && ability.getEffects().size() == 1 && ability.getEffects().stream().allMatch(e -> EFFECTS.contains(e.getClass()));
    }

    static PaymentResources capture(Game game, UUID actor) {
        if (game.getPlayers().values().stream().anyMatch(p -> !game.getState().getTriggered(p.getId()).isEmpty())) return null;
        var player = game.getPlayer(actor);
        var pool = new HashMap<Floating, Integer>();
        for (var item : player.getManaPool().getManaItems()) {
            if (item.count() == 0) continue;
            // Do not equate unrestricted mana with surplus restricted mana or
            // attempt to compare arbitrary conditional spend predicates.
            if (item.isConditional()) return null;
            for (var type : ManaType.values()) {
                int count = item.getMana().get(type);
                if (count > 0) pool.merge(new Floating(item.getSourceId(), type, item.getDuration(), item.getFlag()), count, Integer::sum);
            }
        }
        var permanents = new HashMap<UUID, PermanentResource>();
        for (var permanent : game.getBattlefield().getAllActivePermanents(actor)) {
            var mana = permanent.getAbilities(game).stream().filter(a -> a.isManaAbility()).map(a -> a.getRule()).sorted().toList();
            var counters = new HashMap<String, Integer>();
            permanent.getCounters(game).forEach((name, counter) -> counters.put(name, counter.getCount()));
            permanents.put(permanent.getId(), new PermanentResource(!permanent.isTapped(), mana, counters));
        }
        return new PaymentResources(player.getLife(), Set.copyOf(player.getHand()), permanents, pool);
    }

    boolean dominates(PaymentResources other) {
        if (life < other.life || !hand.containsAll(other.hand)
                || !permanents.keySet().containsAll(other.permanents.keySet())) return false;
        for (var entry : other.permanents.entrySet()) {
            var a = permanents.get(entry.getKey());
            var b = entry.getValue();
            if ((!a.untapped && b.untapped) || !a.mana.equals(b.mana) || !a.counters.equals(b.counters)) return false;
        }
        for (var entry : other.pool.entrySet()) {
            if (pool.getOrDefault(entry.getKey(), 0) < entry.getValue()) return false;
        }
        return !equals(other);
    }
}
