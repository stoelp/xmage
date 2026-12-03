package mtg.ai;

import java.util.*;
import com.google.gson.Gson;
import mage.game.Game;
import mage.game.events.PlayerQueryEvent;

/** Shared replay cache and actor-belief solver for ISMCTS and bounded tactical proofs. */
final class SearchTree {
    private static final Gson JSON=new Gson();
    final ActionSearch.Root root;
    final UUID observer;
    final SearchKnowledge.Constraints knowledge;
    final ActionSearch.Budget budget;
    Map<CacheKey,Object> cache=new HashMap<>();
    int cacheHits,informationSets,incomplete,depthIndependentCacheHits;
    SearchTree(ActionSearch.Root root,UUID observer,SearchKnowledge.Constraints knowledge,ActionSearch.Budget budget) {
        this.root=root;this.observer=observer;this.knowledge=knowledge;this.budget=budget;
    }
    static String information(Game g,PlayerQueryEvent event,List<ActionSearch.Answer> menu) {
        return ActionSearch.profile("informationIdentity",() -> {
            if(!(g.getPlayer(event.getPlayerId()) instanceof ActionSearch.SimPlayer sim) || !sim.answeringQuery)
                return buildInformation(g,event,menu);
            sim.viewGame(g);
            var key=new ActionSearch.SimPlayer.InformationKey(event,List.copyOf(menu),DecisionPlayer.context(),SearchModel.POLICY.get()!=null);
            String cached=sim.queryInformation.get(key);
            if(cached!=null) {ActionSearch.countPhase("informationIdentityCacheHits");return cached;}
            String result=buildInformation(g,event,menu);sim.queryInformation.put(key,result);return result;
        });
    }
    private static String buildInformation(Game g,PlayerQueryEvent event,List<ActionSearch.Answer> menu) {
        // Only observable fields: never serialize an engine state or a hidden
        // hand/library ordering into a decision key.
        var hand=new ArrayList<>(g.getPlayer(event.getPlayerId()).getHand());
        hand.sort(Comparator.comparing(UUID::toString));
        List<Object> publicState=new ArrayList<>();
        publicState.add(g.getActivePlayerId());publicState.add(g.getPriorityPlayerId());
        publicState.add(g.getTurnNum());publicState.add(g.getTurnStepType());
        for(var p:g.getPlayers().values()) publicState.add(List.of(p.getId(),p.getLife(),
            p.getHand().size(),p.getLibrary().size(),new ArrayList<>(p.getGraveyard()),p.getManaPool().toString()));
        for(var p:g.getBattlefield().getAllPermanents()) publicState.add(ViewJson.of(
            new mage.view.PermanentView(p,g.getCard(p.getId()),event.getPlayerId(),g)));
        for(var group:g.getCombat().getGroups()) publicState.add(List.of(group.getAttackers(),group.getBlockers()));
        for(var card:g.getExile().getAllCards(g)) publicState.add(card.getId());
        for(var object:g.getStack()) publicState.add(ActionSearch.stackInformation(g,object));
        var known=SearchKnowledge.capture(g,event.getPlayerId(),event);
        publicState.add(known.hands);publicState.add(known.libraries);publicState.add(known.top);
        if(SearchModel.POLICY.get()!=null) {
            var context=DecisionPlayer.context();
            if(context!=null && context.playerId().equals(event.getPlayerId())) {
                var input=EngineMain.map("purpose",context.purpose());
                var source=context.ability();
                if(source!=null) input.put("source",EngineMain.map("sourceId",source.getSourceId(),
                    "type",source.getAbilityType(),"rule",source.getRule(),"cost",source.getCosts().getText(),
                    "mana",source.getManaCostsToPay().getText()));
                if(context.unpaid()!=null) input.put("unpaid",context.unpaid().getUnpaid().getText());
                var target=context.target();
                if(target!=null) input.put("selection",EngineMain.map("type",target.getClass().getName(),
                    "zone",target.getZone(),"minimum",target.getMinNumberOfTargets(),
                    "maximum",target.getMaxNumberOfTargets(),"selected",target.getTargets()));
                publicState.add(input);
            }
        }
        return JSON.toJson(ActionSearch.informationIdentity(g,event.getPlayerId(),
            List.of(ActionSearch.signature(event),publicState,hand,menu.stream().map(ActionSearch.Answer::dto).toList())));
    }
    record World(int sample,List<ActionSearch.Answer> path) {}
    record Belief(UUID actor,int index,int sample) implements java.io.Serializable {}
    record CacheKey(int depth,int sample,List<ActionSearch.Answer> path,Belief belief) {}
    record ReusableFork(int minimumDepth,ActionSearch.Fork fork) {}
    static final class Leaf {
        final double base;
        final double[] features;
        final Map<String,Object> observation;
        final boolean depthIndependent;
        Double value;
        boolean rollbackBoundaryValuation; // Legacy telemetry; no early boundary leaves are produced.
        boolean rollbackContinuation;
        List<ActionSearch.Recorded> castPlan=List.of();
        String castPlanStatus;
        boolean castPackageComplete,terminal;
        ActionSearch.Commitment commitment;
        ResolvedOutcome resolvedOutcome;
        Map<String,Object> continuationTrace;
        Leaf(double base,double[] features,boolean depthIndependent) {
            this.base=base;this.features=features;this.observation=null;this.depthIndependent=depthIndependent;
        }
        Leaf(Map<String,Object> observation,boolean depthIndependent) {
            this.base=0.;this.features=null;this.observation=observation;this.depthIndependent=depthIndependent;
        }
    }
    Object replay(World world,int depth,ActionSearch.Budget share,Belief belief) {
        CacheKey key=new CacheKey(depth,world.sample(),List.copyOf(world.path()),belief);
        Object cached=cachedReplay(key);
        if(cached!=null) return cached;
        Object outcome=ActionSearch.replay(root,observer,world.path(),depth,share,
            1729L+104729L*world.sample(),knowledge,belief);
        rememberReplay(key,outcome);return outcome;
    }
    Object cachedReplay(CacheKey key) {
        Object exact=cache.get(key);
        if(exact!=null && !(exact instanceof ReusableFork)) {cacheHits++;return exact;}
        // Forks transfer only to equal/deeper caps: a query exposed by
        // a deep pass may be a leaf at a shallower cap.
        // Fully specified leaves remain depth independent within this horizon.
        // Keep sample, path and private belief in the key; never share worlds.
        CacheKey resolved=new CacheKey(0,key.sample(),key.path(),key.belief());
        Object reusable=cache.get(resolved);
        if(reusable instanceof ReusableFork entry) {
            if(key.depth()>=entry.minimumDepth()) {
                cacheHits++;depthIndependentCacheHits++;return entry.fork();
            }
        } else if(reusable!=null) {
            cacheHits++;depthIndependentCacheHits++;return reusable;
        }
        return null;
    }
    void rememberReplay(CacheKey key,Object outcome) {
        CacheKey resolved=new CacheKey(0,key.sample(),key.path(),key.belief());
        Object reusable=cache.get(resolved);
        if(outcome!=null) cache.put(key,outcome);
        if(outcome instanceof Leaf leaf && leaf.depthIndependent) cache.put(resolved,leaf);
        else if(outcome instanceof ActionSearch.Fork fork && fork.reusable
                && (!(reusable instanceof ReusableFork entry) || key.depth()<entry.minimumDepth()))
            cache.put(resolved,new ReusableFork(key.depth(),fork));
    }
    Map<Integer,Double> solve(List<World> worlds,int depth,ActionSearch.Budget share) {
        return solve(worlds,depth,share,null);
    }
    Map<Integer,Double> solve(List<World> worlds,int depth,ActionSearch.Budget share,Belief belief) {
        if(System.nanoTime()>share.deadline) {incomplete++;return null;}
        Map<Integer,Double> values=new LinkedHashMap<>();
        Map<String,List<World>> groups=new LinkedHashMap<>();
        Map<Integer,ActionSearch.Fork> forks=new HashMap<>();
        Map<Integer,Leaf> leaves=new LinkedHashMap<>();
        int cycles=0;
        for(World world:worlds) {
            Object outcome;
            try {outcome=replay(world,depth,share,belief);}
            catch(ActionSearch.RollbackCycle cycle) {cycles++;continue;}
            if(outcome==null) {incomplete++;return null;}
            if(outcome instanceof Double value) values.put(world.sample(),value);
            else if(outcome instanceof Leaf leaf) leaves.put(world.sample(),leaf);
            else {
                var fork=(ActionSearch.Fork)outcome;forks.put(world.sample(),fork);
                groups.computeIfAbsent(fork.information,k -> new ArrayList<>()).add(world);
            }
        }
        // Empty means every paired world returned to the original decision.
        // A mixture is not a complete paired comparison; never fill its gaps
        // with fabricated values or drop a potentially real opposing reply.
        if(cycles>0) {if(cycles==worlds.size()) return Map.of();incomplete++;return null;}
        var unevaluated=leaves.values().stream().filter(leaf -> leaf.value==null).distinct().toList();
        if(!unevaluated.isEmpty()) {
            try {
                double[] predictions=SearchModel.evaluateLeaves(unevaluated,share.deadline);
                if(System.nanoTime()>share.deadline) throw new ActionSearch.Cut("leaf_time_limit");
                for(int i=0;i<predictions.length;i++) unevaluated.get(i).value=predictions[i];
            } catch(ActionSearch.Cut ex) {
                share.failures.merge(ex.reason,1,Integer::sum);incomplete++;return null;
            }
        }
        leaves.forEach((sample,leaf) -> values.put(sample,leaf.base+leaf.value));
        for(var entry:groups.entrySet()) {
            informationSets++;
            var group=entry.getValue();var first=forks.get(group.get(0).sample());
            List<ActionSearch.Answer> ordered=new ArrayList<>(first.choices);
            ActionSearch.Answer preferred=root.ordering.get(entry.getKey());
            if(preferred!=null && ordered.remove(preferred)) ordered.add(0,preferred);
            Map<Integer,Double> best=null;double bestMean=first.actor.equals(observer)?-Double.MAX_VALUE:Double.MAX_VALUE;
            ActionSearch.Answer bestAction=null;
            for(var action:ordered) {
                List<World> children=new ArrayList<>();
                for(var world:group) {
                    var fork=forks.get(world.sample());
                    if(!fork.choices.contains(action)) throw new IllegalStateException("Information-set menu mismatch");
                    List<ActionSearch.Answer> path=new ArrayList<>(fork.trace);path.add(action);
                    children.add(new World(world.sample(),path));
                }
                Map<Integer,Double> candidate;
                if(first.hiddenResponse && belief==null) {
                    // Opponents plan against two actor-scoped beliefs, never
                    // against the root player's actual private hand. Evaluate
                    // their selected response in the original worlds afterward.
                    var left=solve(children,depth,share,new Belief(first.actor,first.trace.size(),0));
                    var right=solve(children,depth,share,new Belief(first.actor,first.trace.size(),1));
                    if(left==null || right==null) return null;
                    if(left.isEmpty() && right.isEmpty()) continue;
                    if(left.isEmpty() || right.isEmpty()) return null;
                    candidate=new LinkedHashMap<>();
                    for(int sample:left.keySet()) candidate.put(sample,(left.get(sample)+right.get(sample))/2);
                } else candidate=solve(children,depth,share,belief);
                // A missing opposing reply is uncertainty, not permission to use
                // the most optimistic of the replies we happened to examine.
                if(candidate==null) return null;
                if(candidate.isEmpty()) continue; // Proven null cycle, not an unsearched reply.
                double mean=candidate.values().stream().mapToDouble(Double::doubleValue).average().orElseThrow();
                if(best==null || (first.actor.equals(observer)?mean>bestMean:mean<bestMean)) {
                    best=candidate;bestMean=mean;bestAction=action;
                }
            }
            if(best==null) return group.size()==worlds.size()?Map.of():null;
            root.ordering.put(entry.getKey(),bestAction);
            if(first.hiddenResponse && belief==null) {
                List<World> selected=new ArrayList<>();
                for(var world:group) {
                    List<ActionSearch.Answer> path=new ArrayList<>(forks.get(world.sample()).trace);path.add(bestAction);
                    selected.add(new World(world.sample(),path));
                }
                best=solve(selected,depth,share,null);
                if(best==null || best.isEmpty()) return null;
            }
            values.putAll(best);
        }
        return values;
    }
}
