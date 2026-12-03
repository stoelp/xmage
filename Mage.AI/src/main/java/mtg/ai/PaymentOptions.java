package mtg.ai;

import java.util.*;
import mage.abilities.Ability;
import mage.abilities.costs.mana.ManaCost;
import mage.constants.ManaType;
import mage.game.Game;

/** Non-interactive probes on isolated engine copies; never spend live mana. */
final class PaymentOptions {
    /** Enumerate potential mana source identities without testing every castable spell.
     * Eligibility still comes from HumanPlayer's usable-mana-ability check,
     * including controller, zone, costs and activation restrictions.
     */
    static Set<UUID> sources(Game game,java.util.function.Predicate<UUID> usable) {
        Set<UUID> ids=new LinkedHashSet<>();
        if(game instanceof SearchDuel search) {
            var shadowed=new HashSet<UUID>();
            for(var object:game.getStack()) {
                shadowed.add(object.getId());
                if(object instanceof mage.game.stack.Spell) shadowed.add(object.getSourceId());
            }
            for(var object:game.getState().getCommand()) shadowed.add(object.getId());
            if(!search.addPossibleManaCards(shadowed,ids))
                for(var card:game.getCards()) ids.add(card.getId());
        } else for(var card:game.getCards()) ids.add(card.getId());
        for(var permanent:game.getBattlefield().getAllActivePermanents()) ids.add(permanent.getId());
        for(var object:game.getStack()) ids.add(object.getId());
        for(var object:game.getState().getCommand()) ids.add(object.getId());
        ids.removeIf(id -> !usable.test(id));
        return ids;
    }
    /** Query-local only: sampling, answers, game copies and state changes must
     * invalidate this cache. Cost/source identity is deliberately not textual.
     */
    static final class QueryCache {
        final Game game;final Ability ability;final ManaCost unpaid;
        final String unpaidText,paidText;
        List<String> types,plan;
        ManaType firstProgressType;
        PoolStep firstProgress;
        final Map<ManaType,Boolean> progress=new EnumMap<>(ManaType.class);
        QueryCache(Game game,Ability ability,ManaCost unpaid) {
            this.game=game;this.ability=ability;this.unpaid=unpaid;
            unpaidText=unpaid.getUnpaid().getText();paidText=unpaid.getPayment().toString();
        }
    }
    private static QueryCache queryCache(Game game,UUID actor,Ability ability,ManaCost unpaid) {
        if(!(game.getPlayer(actor) instanceof ActionSearch.SimPlayer sim) || !sim.answeringQuery || unpaid==null) return null;
        sim.ensureQueryContext(sim.legalityContext());
        var cache=sim.queryPool;
        if(cache==null || cache.game!=game || cache.ability!=ability || cache.unpaid!=unpaid
                || !cache.unpaidText.equals(unpaid.getUnpaid().getText()) || !cache.paidText.equals(unpaid.getPayment().toString()))
            sim.queryPool=cache=new QueryCache(game,ability,unpaid);
        return cache;
    }
    /** A bounded witness, not a claim that failure to find one means unpayable. */
    static List<String> poolPlan(Game live, UUID actorId, Ability ability, ManaCost unpaid) {
        var cache=queryCache(live,actorId,ability,unpaid);
        if(cache!=null && cache.plan!=null) return cache.plan;
        var plan=List.copyOf(ActionSearch.profile("poolProbes",() -> computePoolPlan(live,actorId,ability,unpaid)));
        if(cache!=null) cache.plan=plan;
        return plan;
    }
    private static List<String> computePoolPlan(Game live,UUID actorId,Ability ability,ManaCost unpaid) {
        var cache=queryCache(live,actorId,ability,unpaid);
        try {
            if (!canPlan(live,actorId,unpaid)) return List.of();
            var plan=completeFromPool(live,actorId,ability,unpaid,8,new int[]{48},cache);
            return plan==null?List.of():plan;
        } finally {
            if(cache!=null) cache.firstProgress=null;
        }
    }
    private static final java.util.regex.Pattern FIXED_PAYMENT=java.util.regex.Pattern.compile("(?:\\{(?:\\d+|[WUBRGC])\\})+");
    private static boolean canPlan(Game live,UUID actorId,ManaCost unpaid) {
        var pool=live.getPlayer(actorId).getManaPool();
        // Ordinary costs cannot be completed with fewer pool units.
        return !unpaid.isPaid() && !pool.isEmpty() && FIXED_PAYMENT.matcher(unpaid.getText()).matches()
            && pool.count()>=unpaid.getUnpaid().getMana().count();
    }
    // Preserve the actual detached engine result, including mana provenance
    // and watcher/trigger state. Never infer equivalence from cost strings.
    private record PoolStep(Game game,Ability source,ManaCost cost,boolean progresses) {}
    private static PoolStep probeStep(Game game,UUID actor,Ability ability,ManaCost unpaid,ManaType type) {
        Game probe=poolCopy(game);
        var pool=probe.getPlayer(actor).getManaPool();pool.unlockManaType(type);
        ManaCost cost=unpaid.copy();Ability source=ability.copy();
        int before=cost.getPayment().count();assignPoolPayment(probe,source,cost,pool);
        return new PoolStep(probe,source,cost,cost.getPayment().count()>before);
    }

    private static List<String> completeFromPool(Game state, UUID actorId, Ability ability,
                                                ManaCost unpaid, int depth, int[] probes,QueryCache cache) {
        if (depth == 0) return null;
        for (ManaType type : ManaType.getTrueManaTypes()) {
            if (probes[0]-- <= 0) return null;
            // Only the initial unchanged payment state can reuse poolTypes'
            // negative engine probes. Recursive assignments have changed costs
            // and mana and must retain their own fully isolated checks.
            boolean reusable=cache!=null && queryCache(state,actorId,ability,unpaid)==cache;
            if(reusable && Boolean.FALSE.equals(cache.progress.get(type))) {
                ActionSearch.countPhase("poolPlanNegativeProbeReuses");continue;
            }
            if(poolTypeCannotProgress(state,actorId,ability,unpaid,type)) {
                ActionSearch.countPhase("poolProbeCopiesAvoided");
                if(reusable && queryCache(state,actorId,ability,unpaid)==cache) cache.progress.put(type,false);
                continue;
            }
            PoolStep step;
            if(reusable && type==cache.firstProgressType && cache.firstProgress!=null) {
                ActionSearch.checkPoolProbeDeadline();
                ActionSearch.countPhase("poolPlanPositiveProbeReuses");
                step=cache.firstProgress;cache.firstProgress=null;
            } else step=probeStep(state,actorId,ability,unpaid,type);
            if(reusable && queryCache(state,actorId,ability,unpaid)==cache) cache.progress.put(type,step.progresses());
            if (!step.progresses()) continue;
            if (step.cost().isPaid()) return List.of(type.name());
            if (step.game().getPlayer(actorId).getManaPool().isEmpty()) continue;
            var suffix=completeFromPool(step.game(),actorId,step.source(),step.cost(),depth-1,probes,null);
            if (suffix != null) {
                var result = new ArrayList<String>();
                result.add(type.name());
                result.addAll(suffix);
                return List.copyOf(result);
            }
        }
        return null;
    }

    static List<String> poolTypes(Game live, UUID actorId, Ability ability, ManaCost unpaid) {
        ActionSearch.checkPoolProbeDeadline();
        var cache=queryCache(live,actorId,ability,unpaid);
        if(cache!=null && cache.types!=null) return cache.types;
        var types=List.copyOf(ActionSearch.profile("poolProbes",() -> computePoolTypes(live,actorId,ability,unpaid)));
        if(cache!=null) cache.types=types;
        return types;
    }
    private static List<String> computePoolTypes(Game live,UUID actorId,Ability ability,ManaCost unpaid) {
        var result = new ArrayList<String>();
        if (live.getPlayer(actorId).getManaPool().isEmpty()) return result;
        // The response unlocks a REQUIRED type, not necessarily the physical
        // pool color. Probe every true type so spend-as-though remains valid.
        for (ManaType type : ManaType.getTrueManaTypes())
            if(probePoolType(live,actorId,ability,unpaid,type)) result.add(type.name());
        return result;
    }
    enum Completion { POSSIBLE, IMPOSSIBLE, UNKNOWN }

    /** Eliminate a floating-mana choice only when all remaining pool orderings fail.
     * Callers must rule out mana-source activations and special payments first.
     */
    static List<String> completablePoolTypes(Game game,UUID actor,Ability source,ManaCost unpaid,List<String> offered) {
        if(offered.isEmpty()) return offered;
        int minimum=minimumUnits(unpaid);
        if(minimum>=0 && boundedPoolResources(game,actor)
                && game.getPlayer(actor).getManaPool().count()<minimum) return List.of();
        if(!ordinaryPoolPayment(game,actor,source,unpaid)) return offered;
        var result=new ArrayList<String>();
        int[] probes={32};
        long deadline=System.nanoTime()+10_000_000L;
        for(var type:offered) {
            try {
                if(System.nanoTime()>=deadline || probes[0]--<=0) {result.add(type);continue;}
                var step=probeStep(game,actor,source,unpaid,ManaType.valueOf(type));
                if(!step.progresses() || poolCompletion(step.game(),actor,step.source(),step.cost(),probes,deadline)
                        !=Completion.IMPOSSIBLE) result.add(type);
            } catch(ActionSearch.Cut | RuntimeException uncertain) {
                result.add(type);
            }
        }
        return result;
    }

    /** Return every pool choice we can prove leaves a full ordinary payment. */
    static List<String> verifiedPoolTypes(Game game,UUID actor,Ability source,ManaCost unpaid,List<String> offered,
                                          List<Map<String,Object>> diagnostics) {
        // A positive witness can use the real assignment rules for restricted mana
        // and announced X. Keep the ordinary-only gate for negative proofs below.
        String skipped=offered.isEmpty()?"skipped_empty_pool_menu":null;
        if(skipped!=null) {
            if(diagnostics!=null) diagnostics.add(Map.of("outcome",skipped));
            return List.of();
        }
        var verified=new ArrayList<String>();
        int[] probes={32};
        long deadline=System.nanoTime()+10_000_000L;
        for(var type:offered) {
            String outcome;
            try {
                if(System.nanoTime()>=deadline) outcome="unchecked_deadline";
                else if(probes[0]--<=0) outcome="unchecked_attempt_limit";
                else {
                    var step=probeStep(game,actor,source,unpaid,ManaType.valueOf(type));
                    var result=step.progresses()?poolCompletion(step.game(),actor,step.source(),step.cost(),probes,deadline,true):Completion.IMPOSSIBLE;
                    if(result==Completion.POSSIBLE) verified.add(type);
                    outcome=switch(result) {
                        case POSSIBLE -> "verified";
                        case IMPOSSIBLE -> "mana_dead_end";
                        case UNKNOWN -> System.nanoTime()>=deadline?"deadline":probes[0]<=0?"attempt_limit":"inconclusive_pool_payment";
                    };
                }
            } catch(ActionSearch.Cut | RuntimeException uncertain) { outcome="pool_probe_error"; }
            if(diagnostics!=null) ActionSearch.logPaymentRoute(diagnostics,new ActionSearch.Answer("sendPlayerManaType",type),outcome,null);
            else if(outcome.startsWith("unchecked_")) break;
        }
        return verified;
    }

    static boolean boundedPoolResources(Game game,UUID actor) {
        return ordinaryPoolResourceCount(game,actor) && game.getContinuousEffects().getReplacementEffects().isEmpty();
    }

    private static boolean ordinaryPoolResourceCount(Game game,UUID actor) {
        var pool=game.getPlayer(actor).getManaPool();
        return pool.getClass()==mage.players.ManaPool.class && !pool.isAutoPayment()
            && game.getBattlefield().getAllActivePermanents().stream().flatMap(p -> p.getAbilities(game).stream())
                .noneMatch(a -> a instanceof mage.abilities.TriggeredAbility && a.isManaAbility());
    }

    static boolean boundedSpecialPaymentResources(Game game,UUID actor) {
        if(!ordinaryPoolResourceCount(game,actor)
                || game.getState().getTriggers().values().stream().anyMatch(a -> a.isManaAbility())
                || game.getState().getDelayed().stream().anyMatch(a -> a.isManaAbility())) return false;
        var replacements=game.getContinuousEffects().getReplacementEffects();
        if(replacements.isEmpty()) return true;
        if(!(replacements instanceof mage.abilities.effects.ContinuousEffectsList<?> registered)) return false;
        for(var effect:replacements) {
            var type=effect.getClass();
            // Tap, spend/add mana and exile from the graveyard do not enter the
            // battlefield, untap, destroy, deal damage, or move a permanent to a graveyard.
            if(type==mage.abilities.effects.EntersBattlefieldEffect.class
                    || type==mage.abilities.effects.keyword.StunCounterEffect.class
                    || type==mage.abilities.effects.keyword.ShieldCounterEffect.class
                    || type==mage.abilities.effects.keyword.FinalityCounterEffect.class) continue;
            var sources=registered.getAbility(effect.getId());
            if(sources.isEmpty() || sources.stream().anyMatch(a -> a.getAbilityType()!=mage.constants.AbilityType.STATIC
                    || a.getZone()!=mage.constants.Zone.BATTLEFIELD || a.getSourceId()==null
                    || game.getPermanent(a.getSourceId())!=null || a.isInUseableZone(game,null,null))) return false;
        }
        return true;
    }

    static int optimisticPoolForPips(Game game,UUID actor,List<ManaCost> pips) {
        int usable=0;
        for(var item:game.getPlayer(actor).getManaPool().getManaItems()) {
            // The engine can bypass a source filter for alternate payment mana
            // whose source is a spell. Only exclude ordinary permanent mana
            // rejected by a stable mana-value-only filter on every colored pip.
            if(item.getClass()!=mage.players.ManaPoolItem.class || item.isConditional()
                    || !(item.getSourceObject() instanceof mage.game.permanent.PermanentCard permanent)
                    || permanent.getClass()!=mage.game.permanent.PermanentCard.class
                    || pips.stream().anyMatch(pip -> !stableManaValueRejection(pip,permanent,game))) usable+=item.count();
        }
        return usable;
    }

    /** With the caller's resource-stability checks in force, ordinary land taps
     * cannot enable a special payment if all unpaid symbols reject their mana.
     * Inspect even currently unusable abilities: a tap might enable one. */
    static boolean onlyRejectedTapMana(Game game,ManaCost cost) {
        var unpaid=cost.getUnpaid();
        List<ManaCost> parts=unpaid instanceof mage.abilities.costs.mana.ManaCosts<?> costs?
            List.copyOf(costs):List.of(unpaid);
        return sources(game,id -> {
            var object=game.getObject(id);
            var zone=game.getState().getZone(id);
            if(object==null || zone==null) return false;
            var abilities=object.getAbilities().getActivatedManaAbilities(zone);
            if(abilities.isEmpty()) return false;
            if(!(object instanceof mage.game.permanent.PermanentCard land)
                    || land.getClass()!=mage.game.permanent.PermanentCard.class
                    || !land.isLand(game) || land.isCreature(game)) return true;
            return abilities.stream().anyMatch(a -> !ordinaryLandTapMana(a))
                || parts.stream().anyMatch(p -> !p.isPaid() && !stableManaValueRejection(p,land,game));
        }).isEmpty();
    }

    private static final Set<Class<?>> BASIC_TAP_MANA=Set.of(mage.abilities.mana.WhiteManaAbility.class,
        mage.abilities.mana.BlueManaAbility.class,mage.abilities.mana.BlackManaAbility.class,
        mage.abilities.mana.RedManaAbility.class,mage.abilities.mana.GreenManaAbility.class,
        mage.abilities.mana.ColorlessManaAbility.class);

    private record TapRoute(String name,Set<Class<?>> mana) {}
    // Explore resource-diverse ordinary lands first. This is ordering only:
    // apparently interchangeable lands can still differ by identity or effects.
    static Map<ActionSearch.Answer,ActionSearch.Answer> tapRouteGroups(Game game,List<ActionSearch.Answer> menu,
            Map<ActionSearch.Answer,ActionSearch.Answer> responses) {
        var groups=new HashMap<TapRoute,ActionSearch.Answer>();
        var members=new HashMap<ActionSearch.Answer,ActionSearch.Answer>();
        for(var answer:menu) {
            if(!answer.action().equals("sendPlayerUUID")) continue;
            var land=game.getPermanent(UUID.fromString(responses.getOrDefault(answer,answer).value().toString()));
            if(land==null || land.getClass()!=mage.game.permanent.PermanentCard.class || !land.isLand(game)
                    || land.isCreature(game) || !land.getAttachments().isEmpty()) continue;
            var abilities=land.getAbilities(game).getActivatedManaAbilities(mage.constants.Zone.BATTLEFIELD);
            if(abilities.isEmpty() || abilities.stream().anyMatch(a -> !ordinaryLandTapMana(a))) continue;
            var colors=new HashSet<Class<?>>();
            for(var ability:abilities) colors.add(ability.getClass());
            members.put(answer,groups.computeIfAbsent(new TapRoute(land.getName(),colors),key -> answer));
        }
        return groups.size()<members.size()?Map.copyOf(members):Map.of();
    }

    private static boolean ordinaryLandTapMana(Ability ability) {
        return BASIC_TAP_MANA.contains(ability.getClass()) && ability.getManaCosts().isEmpty()
            && ability.getCosts().size()==1
            && ability.getCosts().get(0).getClass()==mage.abilities.costs.common.TapSourceCost.class
            && ability.getEffects().size()==1
            && ability.getEffects().get(0).getClass()==mage.abilities.effects.mana.BasicManaEffect.class;
    }

    private static boolean stableManaValueRejection(ManaCost pip,mage.game.permanent.PermanentCard source,Game game) {
        if(!(pip.getSourceFilter() instanceof mage.filter.FilterPermanent filter)
                || filter.getClass()!=mage.filter.FilterPermanent.class
                || filter.getPredicates().stream().anyMatch(p -> p.getClass()!=mage.filter.predicate.mageobject.ManaValuePredicate.class))
            return false;
        return !filter.match(source,game);
    }

    static boolean poolCannotComplete(Game game,UUID actor,Ability source,ManaCost cost,long deadline) {
        return poolCompletion(game,actor,source,cost,new int[]{32},deadline)==Completion.IMPOSSIBLE;
    }

    /** Minimum number of mana units for an already formed, ordinary or hybrid cost.
     * Outside the supported cost shapes there is no negative proof.
     */
    static int minimumUnits(ManaCost cost) {
        if(cost.isPaid()) return 0;
        var unpaid=cost.getUnpaid();
        if(!standardManaCost(unpaid)) return -1;
        if(unpaid instanceof mage.abilities.costs.mana.ManaCosts<?> parts) {
            int units=0;
            for(var part:parts) {
                int n=minimumPartUnits(part);
                if(n<0) return -1;
                units+=n;
            }
            return units;
        }
        return minimumPartUnits(unpaid);
    }

    private static int minimumPartUnits(ManaCost part) {
        if(part.isPaid()) return 0;
        return part.getManaOptions().stream().mapToInt(mage.Mana::count).min().orElse(-1);
    }

    private static boolean ordinaryPoolPayment(Game game,UUID actor,Ability source,ManaCost cost) {
        if(!standardManaCost(cost) || !standardManaCost(source.getManaCostsToPay())) return false;
        var pool=game.getPlayer(actor).getManaPool();
        if(pool.getClass()!=mage.players.ManaPool.class || pool.isAutoPayment()) return false;
        for(var item:pool.getManaItems())
            if(item.getClass()!=mage.players.ManaPoolItem.class || item.isConditional() || item.getFlag()) return false;
        var effects=game.getContinuousEffects();
        return effects.getClass()==mage.abilities.effects.ContinuousEffects.class
            && effects.getApplicableAsThoughEffects(mage.constants.AsThoughEffectType.SPEND_OTHER_MANA,game).isEmpty()
            && effects.getApplicableAsThoughEffects(mage.constants.AsThoughEffectType.SPEND_ONLY_MANA,game).isEmpty();
    }

    private static Completion poolCompletion(Game game,UUID actor,Ability source,ManaCost cost,int[] probes,long deadline) {
        return poolCompletion(game,actor,source,cost,probes,deadline,false);
    }

    private static Completion poolCompletion(Game game,UUID actor,Ability source,ManaCost cost,int[] probes,long deadline,
                                             boolean witnessOnly) {
        if(cost.isPaid()) return Completion.POSSIBLE;
        boolean ordinary=ordinaryPoolPayment(game,actor,source,cost);
        if(System.nanoTime()>=deadline) return Completion.UNKNOWN;
        var pool=game.getPlayer(actor).getManaPool();
        int minimum=minimumUnits(cost);
        // Restricted mana can contribute at most its physical count, regardless
        // of eligibility or which symbol the engine assigns it to.
        if(minimum>=0 && pool.count()<minimum && (ordinary || boundedPoolResources(game,actor)))
            return Completion.IMPOSSIBLE;
        if(!ordinary && !witnessOnly) return Completion.UNKNOWN;
        if(pool.isEmpty()) return witnessOnly?Completion.UNKNOWN:Completion.IMPOSSIBLE;
        boolean unknown=witnessOnly;
        for(var type:ManaType.getTrueManaTypes()) {
            if(ordinary && (pool.get(type)<=0 || !acceptsUnlockedType(cost,type))) continue;
            if(System.nanoTime()>=deadline || probes[0]--<=0) return Completion.UNKNOWN;
            var step=probeStep(game,actor,source,cost,type);
            if(!step.progresses()) continue;
            var outcome=poolCompletion(step.game(),actor,step.source(),step.cost(),probes,deadline,witnessOnly);
            if(outcome==Completion.POSSIBLE) return outcome;
            unknown|=outcome==Completion.UNKNOWN;
        }
        return unknown?Completion.UNKNOWN:Completion.IMPOSSIBLE;
    }

    /** Validate only an observed response; newly searched menus still call poolTypes. */
    static boolean poolTypeProgress(Game live,UUID actorId,Ability ability,ManaCost unpaid,String name) {
        final ManaType type;
        try {type=ManaType.valueOf(name);}
        catch(IllegalArgumentException invalid) {return false;}
        if(!ManaType.getTrueManaTypes().contains(type)) return false;
        return ActionSearch.profile("poolProbes",() -> probePoolType(live,actorId,ability,unpaid,type));
    }
    private static boolean probePoolType(Game live,UUID actorId,Ability ability,ManaCost unpaid,ManaType type) {
        ActionSearch.checkPoolProbeDeadline();
        if(live.getPlayer(actorId).getManaPool().isEmpty()) return false;
        var cache=queryCache(live,actorId,ability,unpaid);
        if(cache!=null && cache.progress.containsKey(type)) {
            ActionSearch.countPhase("poolProbeCacheHits");return cache.progress.get(type);
        }
        if(poolTypeCannotProgress(live,actorId,ability,unpaid,type)) {
            ActionSearch.countPhase("poolProbeCopiesAvoided");
            if(cache!=null) cache.progress.put(type,false);
            return false;
        }
        var step=probeStep(live,actorId,ability,unpaid,type);
        if(cache!=null && queryCache(live,actorId,ability,unpaid)==cache) {
            cache.progress.put(type,step.progresses());
            if(step.progresses() && cache.plan==null) {
                if(step.cost().isPaid()) {
                    cache.plan=List.of(type.name());cache.firstProgress=null;
                } else if(cache.firstProgress==null && canPlan(live,actorId,unpaid)) {
                    // Bound retention to one exact successor per active query.
                    cache.firstProgressType=type;cache.firstProgress=step;
                }
            }
        }
        return step.progresses();
    }
    /** Negative-only: keep engine probes for every potentially successful assignment. */
    private static boolean poolTypeCannotProgress(Game game,UUID actor,Ability source,ManaCost cost,ManaType type) {
        return ordinaryPoolPayment(game,actor,source,cost)
            && (game.getPlayer(actor).getManaPool().get(type)<=0 || !acceptsUnlockedType(cost,type));
    }
    private static boolean acceptsUnlockedType(ManaCost cost,ManaType type) {
        var kind=cost.getClass();
        if(kind==mage.abilities.costs.mana.ManaCostsImpl.class) {
            for(var part:(mage.abilities.costs.mana.ManaCosts<?>)cost)
                if(!part.isPaid() && acceptsUnlockedType(part,type)) return true;
            return false;
        }
        if(kind==mage.abilities.costs.mana.HybridManaCost.class) {
            var hybrid=(mage.abilities.costs.mana.HybridManaCost)cost;
            // testPay over-approximates hybrid payment in the pinned engine.
            // assignPayment tries only these two colors.
            var color=switch(type) {
                case WHITE -> mage.constants.ColoredManaSymbol.W;
                case BLUE -> mage.constants.ColoredManaSymbol.U;
                case BLACK -> mage.constants.ColoredManaSymbol.B;
                case RED -> mage.constants.ColoredManaSymbol.R;
                case GREEN -> mage.constants.ColoredManaSymbol.G;
                default -> null;
            };
            return color!=null && (color==hybrid.getMana1() || color==hybrid.getMana2());
        }
        if(kind==mage.abilities.costs.mana.ColoredManaCost.class || kind==mage.abilities.costs.mana.ColorlessManaCost.class)
            return cost.testPay(UNIT_MANA.get(type));
        return true;
    }
    private static final Map<ManaType,mage.Mana> UNIT_MANA=unitMana();
    private static Map<ManaType,mage.Mana> unitMana() {
        var result=new EnumMap<ManaType,mage.Mana>(ManaType.class);
        for(var type:ManaType.getTrueManaTypes()) {
            var mana=new mage.Mana();mana.increase(type);result.put(type,mana);
        }
        return result;
    }
    private static boolean standardManaCost(ManaCost cost) {
        if(cost.isPhyrexian()) return false;
        Class<?> type=cost.getClass();
        if(type==mage.abilities.costs.mana.ManaCostsImpl.class) {
            for(var part:(mage.abilities.costs.mana.ManaCosts<?>)cost) if(!standardManaCost(part)) return false;
            return true;
        }
        return type==mage.abilities.costs.mana.ColoredManaCost.class
            || type==mage.abilities.costs.mana.GenericManaCost.class
            || type==mage.abilities.costs.mana.ColorlessManaCost.class
            || type==mage.abilities.costs.mana.HybridManaCost.class;
    }
    private static Game poolCopy(Game state) {
        ActionSearch.checkPoolProbeDeadline();ActionSearch.countPhase("poolProbeSimulationCopies");
        Game copy=ActionSearch.profile("poolProbeCopy",state::createSimulationForAI);
        ActionSearch.checkPoolProbeDeadline();return copy;
    }
    private static void assignPoolPayment(Game game,Ability source,ManaCost cost,mage.players.ManaPool pool) {
        ActionSearch.checkPoolProbeDeadline();ActionSearch.countPhase("poolProbeAssignments");
        ActionSearch.profile("poolProbeAssignment",() -> {
            cost.assignPayment(game,source,pool,source.getManaCostsToPay());return null;
        });
        ActionSearch.checkPoolProbeDeadline();
    }
}
