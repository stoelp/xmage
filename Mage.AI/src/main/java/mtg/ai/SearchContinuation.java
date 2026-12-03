package mtg.ai;

import java.util.*;
import mage.game.Game;
import mage.game.events.PlayerQueryEvent;

/** Operation-local fast continuations and selection-only partial trees; no games or call stacks.
 * Partial trees guide selection, but never transplant sampled hidden worlds or
 * replay results. Each new decision earns its own fresh paired search evidence.
 */
final class SearchContinuation {
    private static final boolean DIAGNOSE="1".equals(System.getenv("MTG_AI_SEARCH_CONTINUATION_DIAGNOSTICS"));
    record State(String digest,Map<String,String> sections) {
        @Override public boolean equals(Object other) {return other instanceof State s && digest.equals(s.digest);}
        @Override public int hashCode() {return digest.hashCode();}
        List<String> differences(State other) {
            var keys=new TreeSet<>(sections.keySet());keys.addAll(other.sections.keySet());
            keys.removeIf(key -> Objects.equals(sections.get(key),other.sections.get(key)));
            return List.copyOf(keys);
        }
    }
    record Witness(List<ActionSearch.Recorded> prefix,State state,String information,boolean warmOnly) {
        Witness {prefix=List.copyOf(prefix);}
        Witness(List<ActionSearch.Recorded> prefix,String state,String information) {
            this(prefix,new State(state,Map.of()),information,false);
        }
    }
    record WarmEdge(int visits,double mean) {}
    record WarmNode(UUID actor,Set<ActionSearch.Answer> menu,Map<ActionSearch.Answer,WarmEdge> edges) {
        WarmNode {menu=Set.copyOf(menu);edges=Map.copyOf(edges);}
    }
    record WarmStart(String information,Map<String,WarmNode> nodes) {
        WarmStart {nodes=Map.copyOf(nodes);}
    }
    record Entry(UUID actor,Witness witness,Set<ActionSearch.Answer> menu,
                 List<Map<String,Object>> candidates,int samples,String model,WarmStart warmStart) {}
    static final int LIMIT=128, WARM_NODE_LIMIT=128, WARM_VISIT_LIMIT=64;
    final Map<List<ActionSearch.Recorded>,Entry> entries=new LinkedHashMap<>();
    private WarmStart pending;
    private boolean prunedOnAdvance;

    WarmStart takeWarmStart() {var value=pending;pending=null;return value;}

    /** Move between native operations in the same live priority window.
     * Only the actual wire history survives, and only as selection guidance. */
    void advance(List<ActionSearch.Recorded> observed) {
        pending=null;
        if(entries.isEmpty()) return;
        var retained=new LinkedHashMap<List<ActionSearch.Recorded>,Entry>();
        for(var entry:entries.values()) {
            var witness=entry.witness;
            if(entry.warmStart==null || !CastPlanWitnesses.startsWith(witness.prefix,observed)) continue;
            var next=new Witness(witness.prefix.subList(observed.size(),witness.prefix.size()),
                witness.state,witness.information,true);
            retained.put(next.prefix,new Entry(entry.actor,next,entry.menu,List.of(),entry.samples,entry.model,entry.warmStart));
        }
        if(DIAGNOSE) prunedOnAdvance=retained.isEmpty();
        entries.clear();entries.putAll(retained);
    }

    static State state(Game game,UUID actor) {
        // Full observer view (not merely the board), plus knowledge and query
        // context in information(). Raw live identities must match exactly:
        // ambiguous/generated objects cause a miss, never a guessed remapping.
        if(game.getActivePlayerId()==null || game.getPriorityPlayerId()==null) return null;
        try {
            var view=new LinkedHashMap<>(EngineMain.playerViewFrozen(game,actor,false));
            // Replays wrap native opponents in HumanPlayer. XMage's DTO shows
            // non-human opponents' sideboards but hides human opponents' sideboards.
            // Keep the observer's own sideboard; ignore that opponent UI difference.
            if(view.get("players") instanceof List<?> players) view.put("players",players.stream().map(player -> {
                if(!(player instanceof Map<?,?> fields)) return player;
                var visible=new LinkedHashMap<>(fields);
                visible.remove("isHuman");
                if(Boolean.FALSE.equals(fields.get("controlled"))) visible.remove("sideboard");
                return visible;
            }).toList());
            var input=EngineMain.map("view",view);
            var context=DecisionPlayer.context();
            if(context!=null && context.playerId().equals(actor)) {
                input.put("purpose",context.purpose());
                var ability=context.ability();
                if(ability!=null) input.put("ability",EngineMain.map("source",ability.getSourceId(),
                    "type",ability.getAbilityType(),"rule",ability.getRule(),"cost",ability.getCosts().getText(),
                    "mana",ability.getManaCostsToPay().getText()));
                if(context.unpaid()!=null) input.put("unpaid",context.unpaid().getUnpaid().getText());
                var target=context.target();
                if(target!=null) input.put("target",EngineMain.map("type",target.getClass().getName(),
                    "zone",target.getZone(),"minimum",target.getMinNumberOfTargets(),
                    "maximum",target.getMaxNumberOfTargets(),"selected",target.getTargets()));
            }
            String digest=ActionSearch.observerState(input);
            if(!DIAGNOSE) return new State(digest,Map.of());
            var sections=ActionSearch.observerViewSections(view);
            input.forEach((key,value) -> {if(!key.equals("view")) sections.put("query."+key,ActionSearch.observerState(value));});
            return new State(digest,Map.copyOf(sections));
        }
        catch(ActionSearch.Cut | RuntimeException unavailable) {return null;} // Unsupported views disable reuse, not search.
    }
    static String model() {
        return ActionSearch.observerState(EngineMain.map("weights",SearchModel.WEIGHTS.get(),
            "priors",SearchModel.PRIORS.get(),"residual",SearchModel.RESIDUAL.get(),
            "policy",SearchModel.POLICY.get()!=null,"leaves",SearchModel.LEAVES.get()!=null,
            "slot",ReplayFailureCapture.SLOT.get()));
    }
    boolean reuse(ActionSearch.Root root,Game game,PlayerQueryEvent event,List<ActionSearch.Answer> choices,
                  int samples,Map<String,Object> result) {
        return reuse(root,game,event,choices,samples,result,true);
    }
    boolean reuse(ActionSearch.Root root,Game game,PlayerQueryEvent event,List<ActionSearch.Answer> choices,
                  int samples,Map<String,Object> result,boolean allowComplete) {
        pending=null;
        boolean hadEntries=DIAGNOSE && !entries.isEmpty();
        entries.keySet().removeIf(prefix -> prefix.size()<root.prefix.size()
            || !prefix.subList(0,root.prefix.size()).equals(root.prefix));
        var entry=entries.get(root.prefix);
        if(entry==null) {
            result.put("continuationMissReason","no_matching_query");
            if(DIAGNOSE) result.put("continuationPrefixMiss",!entries.isEmpty()?"descendants_only":hadEntries?"prefix_diverged":
                prunedOnAdvance?"pruned_on_operation_advance":"no_retained_entry");
            prunedOnAdvance=false;
            return false;
        }
        prunedOnAdvance=false;
        String mismatch=null;
        try {
            if(!entry.actor.equals(event.getPlayerId())) mismatch="actor_changed";
            else if(entry.samples!=samples) mismatch="samples_changed";
            else if(!entry.model.equals(model())) mismatch="model_changed";
            else if(!entry.menu.equals(new HashSet<>(choices))) mismatch="menu_changed";
            else if(!entry.witness.information.equals(SearchTree.information(game,event,choices))) mismatch="information_changed";
            else {
                var actual=state(game,event.getPlayerId());
                if(!entry.witness.state.equals(actual)) {
                    mismatch="state_changed";
                    if(DIAGNOSE) {
                        if(actual==null) result.put("continuationStateUnavailable",true);
                        else result.put("continuationStateChangedSections",entry.witness.state.differences(actual));
                    }
                }
            }
        } catch(ActionSearch.Cut | RuntimeException unavailable) {mismatch="validation_unavailable";}
        if(mismatch!=null) {
            result.put("continuationMissReason",mismatch);
            // A changed menu, response, reveal, or observation must earn fresh
            // evidence. Do not leave stale descendants available after a miss.
            entries.clear();return false;
        }
        if(!allowComplete || entry.witness.warmOnly || entry.candidates.isEmpty()) {
            pending=entry.warmStart;
            return false; // The caller must still collect fresh paired evidence.
        }
        result.put("supported",true);result.put("candidates",entry.candidates);
        result.put("algorithm","paired_information_set_iterative_minimax");
        result.put("completedDepth",1);result.put("completedSamples",samples);
        result.put("operation",root.kind);result.put("horizon","bounded_engine_operation");
        result.put("continuationCacheHit",true);result.put("continuationReused",true);
        result.put("continuationSource","fully_evaluated_subtree");
        result.put("continuationReuseMode","complete");
        result.put("evaluatedNodes",0);result.put("searchTimingMs",EngineMain.map("total",0.,"replay",0.,"snapshotCopy",0.));
        return true;
    }
    void retain(UUID actor,int samples,Map<InformationSetMcts.ReplayKey,Object> cache) {
        retain(actor,samples,cache,Map.of());
    }
    void retain(UUID actor,int samples,Map<InformationSetMcts.ReplayKey,Object> cache,
                Map<String,InformationSetMcts.Node> nodes) {
        String model=model();
        var warmNodes=new LinkedHashMap<String,WarmNode>();
        for(var item:nodes.entrySet()) {
            if(warmNodes.size()>=WARM_NODE_LIMIT) break;
            var node=item.getValue();
            if(!node.actor.equals(actor)) continue; // Never export an opponent's private planning state.
            var edges=new LinkedHashMap<ActionSearch.Answer,WarmEdge>();
            for(var edge:node.edges.values()) {
                // Export only this search's completed observations, not inherited
                // guidance, pending reservations, failures, or evidence counters.
                int visits=edge.visits+edge.discoveryVisits;
                if(visits>0 && Double.isFinite(edge.mean()))
                    edges.put(edge.action,new WarmEdge(Math.min(visits,WARM_VISIT_LIMIT),edge.mean()));
            }
            if(!edges.isEmpty()) warmNodes.put(item.getKey(),new WarmNode(actor,node.edges.keySet(),edges));
        }
        Map<String,WarmNode> immutableWarmNodes=Map.copyOf(warmNodes);
        for(var item:cache.entrySet()) {
            if(item.getKey().sample()!=0 || !(item.getValue() instanceof ActionSearch.Fork first)
                    || first.continuation==null || !first.actor.equals(actor)) continue;
            if(entries.size()>=LIMIT && !entries.containsKey(first.continuation.prefix)) continue;
            var forks=new ArrayList<ActionSearch.Fork>();
            boolean complete=true;
            for(int sample=0;sample<samples;sample++) {
                Object outcome=cache.get(new InformationSetMcts.ReplayKey(sample,item.getKey().path()));
                if(!(outcome instanceof ActionSearch.Fork fork) || !same(first,fork)) {complete=false;break;}
                forks.add(fork);
            }
            if(!complete) continue;
            boolean hasWarm=warmNodes.containsKey(first.information);
            if(first.continuation.warmOnly && !hasWarm) continue;
            complete=!first.continuation.warmOnly;
            var candidates=new ArrayList<Map<String,Object>>();
            if(complete) for(var answer:first.choices) {
                double[] values=values(cache,forks,answer,actor,samples,0);
                if(values==null) {complete=false;break;}
                double mean=Arrays.stream(values).average().orElseThrow(),variance=0;
                for(double value:values) variance+=(value-mean)*(value-mean);
                candidates.add(EngineMain.map("action",answer.action(),"value",answer.value(),"score",mean,
                    "scoreStdError",samples<2?0.:Math.sqrt(variance/(samples*(samples-1.))),"sampleCount",samples));
            }
            if(complete || hasWarm) {
                var previous=entries.get(first.continuation.prefix);
                // A later incomplete pass must not erase a complete fast path.
                if(!complete && previous!=null && !previous.candidates.isEmpty()
                        && previous.samples==samples && previous.model.equals(model)
                        && previous.witness.equals(first.continuation)) continue;
                entries.put(first.continuation.prefix,new Entry(actor,first.continuation,
                    Set.copyOf(first.choices),complete?List.copyOf(candidates):List.of(),samples,model,
                    hasWarm?new WarmStart(first.information,immutableWarmNodes):null));
            }
        }
    }
    private static boolean same(ActionSearch.Fork first,ActionSearch.Fork other) {
        return other.continuation!=null && first.actor.equals(other.actor) && !other.hiddenResponse
            && first.continuation.equals(other.continuation)
            && new HashSet<>(first.choices).equals(new HashSet<>(other.choices));
    }
    private static double[] values(Map<InformationSetMcts.ReplayKey,Object> cache,List<ActionSearch.Fork> forks,
                                   ActionSearch.Answer answer,UUID actor,int samples,int depth) {
        if(depth>64) return null;
        double[] values=new double[samples];
        var children=new ArrayList<ActionSearch.Fork>();
        for(int sample=0;sample<samples;sample++) {
            var path=new ArrayList<>(forks.get(sample).trace);path.add(answer);
            Object outcome=cache.get(new InformationSetMcts.ReplayKey(sample,List.copyOf(path)));
            // Bare terminal scores lack scripted-path provenance; abstain too.
            if(outcome instanceof SearchTree.Leaf leaf && leaf.depthIndependent && leaf.value!=null)
                values[sample]=leaf.base+leaf.value;
            else if(outcome instanceof ActionSearch.Fork fork && fork.actor.equals(actor) && fork.continuation!=null)
                children.add(fork);
            else return null; // Missing, scripted, opposing, or unevaluated work is never evidence.
        }
        if(children.isEmpty()) return Arrays.stream(values).allMatch(Double::isFinite)?values:null;
        if(children.size()!=samples) return null;
        var first=children.get(0);
        if(children.stream().anyMatch(fork -> !same(first,fork))) return null;
        double[] best=null;double bestMean=Double.NEGATIVE_INFINITY;
        for(var next:first.choices) {
            var candidate=values(cache,children,next,actor,samples,depth+1);
            if(candidate==null) return null;
            double mean=Arrays.stream(candidate).average().orElseThrow();
            if(best==null || mean>bestMean) {best=candidate;bestMean=mean;}
        }
        return best;
    }
}
