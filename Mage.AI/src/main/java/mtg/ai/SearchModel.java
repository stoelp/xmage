package mtg.ai;

import java.util.*;
import mage.game.Game;
import mage.game.permanent.Permanent;

/** Dispatch main-network search observations or the legacy portable evaluator. */
final class SearchModel {
    static final int SIZE=12;
    static final int FEATURES=18,HIDDEN=16,RESIDUAL_SIZE=HIDDEN*FEATURES+2*HIDDEN;
    static final ThreadLocal<double[]> WEIGHTS=ThreadLocal.withInitial(() -> new double[SIZE]);
    static final ThreadLocal<double[]> RESIDUAL=ThreadLocal.withInitial(() -> new double[RESIDUAL_SIZE]);
    static final ThreadLocal<SearchLeafBridge.Evaluator> LEAVES=new ThreadLocal<>();
    static final ThreadLocal<SearchPolicyBridge.Evaluator> POLICY=new ThreadLocal<>();
    static final ThreadLocal<Boolean> PROOF_ONLY=ThreadLocal.withInitial(() -> false);
    // Parallel root and actor-belief replays defer priors. The coordinator
    // publishes network results before traversing either kind of fork.
    static final ThreadLocal<Boolean> DEFER_PRIORS=ThreadLocal.withInitial(() -> false);
    static int evaluatePriors(List<ActionSearch.Fork> forks,ActionSearch.Root root,int batchSize,long deadline) {
        var pending=new LinkedHashMap<String,ActionSearch.Fork>();
        for(var fork:forks) if(fork.pendingPolicy!=null && !root.policyPriors.containsKey(fork.information))
            pending.putIfAbsent(fork.information,fork);
        var work=new ArrayList<>(pending.values());
        for(int offset=0;offset<work.size();offset+=batchSize) {
            if(System.nanoTime()>=deadline) throw new ActionSearch.Cut("leaf_time_limit");
            var batch=work.subList(offset,Math.min(work.size(),offset+batchSize));
            var predictions=POLICY.get().evaluate(batch.stream().map(f -> f.pendingPolicy).toList(),deadline);
            if(System.nanoTime()>=deadline) throw new ActionSearch.Cut("leaf_time_limit");
            for(int i=0;i<batch.size();i++) {
                var fork=batch.get(i);var priors=new LinkedHashMap<ActionSearch.Answer,Double>();
                for(int j=0;j<fork.choices.size();j++) priors.put(fork.choices.get(j),predictions.get(i).priors()[j]);
                root.policyPriors.put(fork.information,Map.copyOf(priors));
            }
        }
        // Publish only completed network results, never temporary uniform
        // priors. Reorder exactly as the synchronous replay path does.
        for(var fork:forks) if(fork.pendingPolicy!=null) {
            fork.priors=root.policyPriors.get(fork.information);
            var ordered=new ArrayList<>(fork.choices);
            ordered.sort(Comparator.comparingDouble(a -> -fork.priors.get(a)));
            fork.choices=List.copyOf(ordered);fork.pendingPolicy=null;
        }
        if(root.policyPriors.size()>2048) root.policyPriors.clear();
        return work.size();
    }
    private record ValueFeatures(double[] values) {
        @Override public boolean equals(Object other) {
            return other instanceof ValueFeatures key && Arrays.equals(values,key.values);
        }
        @Override public int hashCode() {return Arrays.hashCode(values);}
    }
    private static final boolean DEDUPLICATE_LEAVES="1".equals(System.getenv().getOrDefault("MTG_AI_SEARCH_DEDUP_LEAVES","1"));
    static double[] evaluateLeaves(List<SearchTree.Leaf> leaves,long deadline) {
        return evaluateLeaves(leaves,deadline,DEDUPLICATE_LEAVES);
    }
    private static final boolean COUNT_LEAVES="1".equals(System.getenv("MTG_AI_SEARCH_COUNT_LEAVES"));
    private static final long[] LEAF_COUNTS=new long[2];
    static long[] leafCounts() {
        synchronized(LEAF_COUNTS) {return LEAF_COUNTS.clone();}
    }
    private static void countLeaves(int before,int after) {
        if(COUNT_LEAVES) synchronized(LEAF_COUNTS) {LEAF_COUNTS[0]+=before;LEAF_COUNTS[1]+=after;}
    }
    static double[] evaluateLeaves(List<SearchTree.Leaf> leaves,long deadline,boolean deduplicate) {
        if(System.nanoTime()>=deadline) throw new ActionSearch.Cut("leaf_time_limit");
        if(!deduplicate || leaves.size()<2) return evaluateDistinctLeaves(leaves,deadline,leaves.size());
        // Share only the prediction for exactly equal evaluator inputs. Do not
        // merge engine states, sampled worlds, per-path base scores or visits.
        var unique=new ArrayList<SearchTree.Leaf>(leaves.size());
        var indices=new HashMap<Object,Integer>();
        var slots=new int[leaves.size()];
        boolean portable=POLICY.get()==null;
        for(int i=0;i<leaves.size();i++) {
            var leaf=leaves.get(i);
            Object key=portable?new ValueFeatures(leaf.features):leaf.observation;
            slots[i]=indices.computeIfAbsent(key,ignored -> {unique.add(leaf);return unique.size()-1;});
        }
        var values=evaluateDistinctLeaves(unique,deadline,leaves.size());
        if(unique.size()==leaves.size()) return values;
        var expanded=new double[leaves.size()];
        for(int i=0;i<slots.length;i++) expanded[i]=values[slots[i]];
        return expanded;
    }
    private static double[] evaluateDistinctLeaves(List<SearchTree.Leaf> leaves,long deadline,int before) {
        if(System.nanoTime()>=deadline) throw new ActionSearch.Cut("leaf_time_limit");
        countLeaves(before,leaves.size());
        if(POLICY.get()==null) return evaluate(leaves.stream().map(l -> l.features).toList(),deadline);
        var predictions=POLICY.get().evaluate(leaves.stream().map(l -> l.observation).toList(),deadline);
        if(System.nanoTime()>=deadline) throw new ActionSearch.Cut("leaf_time_limit");
        return predictions.stream().mapToDouble(SearchPolicyBridge.Prediction::value).toArray();
    }
    static Map<ActionSearch.Answer,Double> policyPriors(Game game,mage.game.events.PlayerQueryEvent event,
            List<ActionSearch.Answer> choices,Map<ActionSearch.Answer,ActionSearch.Answer> responses,
            long deadline,ActionSearch.Root root) {
        return policyPriors(game,event,choices,responses,deadline,root,null);
    }
    static Map<ActionSearch.Answer,Double> policyPriors(Game game,mage.game.events.PlayerQueryEvent event,
            List<ActionSearch.Answer> choices,Map<ActionSearch.Answer,ActionSearch.Answer> responses,
            long deadline,ActionSearch.Root root,String information) {
        if(POLICY.get()==null || PROOF_ONLY.get()) {
            // The actor-visible information key is already built for this
            // fork. Reuse frozen portable priors across paired worlds/passes,
            // avoiding repeated feature and engine-controller lookups. Keep
            // proof-only neutral priors separate from main-network entries.
            String key=POLICY.get()==null && information!=null?"portable:"+information:null;
            if(key!=null && root.policyPriors.containsKey(key)) return root.policyPriors.get(key);
            var result=new LinkedHashMap<ActionSearch.Answer,Double>();
            for(var a:choices) result.put(a,POLICY.get()==null?prior(game,event.getPlayerId(),a):0.);
            if(key!=null) {
                if(root.policyPriors.size()>2048) root.policyPriors.clear();
                root.policyPriors.put(key,result);
            }
            return result;
        }
        if(System.nanoTime()>=deadline) throw new ActionSearch.Cut("leaf_time_limit");
        String key=information==null?SearchTree.information(game,event,choices):information;
        if(System.nanoTime()>=deadline) throw new ActionSearch.Cut("leaf_time_limit");
        if(root.policyPriors.containsKey(key)) return root.policyPriors.get(key);
        var observation=SearchPolicyObservation.policy(game,event,choices,responses);
        var prediction=POLICY.get().evaluate(List.of(observation),deadline).get(0);
        if(System.nanoTime()>=deadline) throw new ActionSearch.Cut("leaf_time_limit");
        var result=new LinkedHashMap<ActionSearch.Answer,Double>();
        for(int i=0;i<choices.size();i++) result.put(choices.get(i),prediction.priors()[i]);
        if(root.policyPriors.size()>2048) root.policyPriors.clear();
        root.policyPriors.put(key,result);
        return result;
    }
    static double[] evaluate(List<double[]> rows,long deadline) {
        if(System.nanoTime()>deadline) throw new ActionSearch.Cut("leaf_time_limit");
        var external=LEAVES.get();
        double[] values=external==null?rows.stream().mapToDouble(SearchModel::value).toArray():external.evaluate(rows,deadline);
        if(System.nanoTime()>deadline) throw new ActionSearch.Cut("leaf_time_limit");
        return values;
    }
    static final int ACTION_SIZE=8;
    static final ThreadLocal<double[]> PRIORS=ThreadLocal.withInitial(() -> new double[ACTION_SIZE]);
    static double[] actionFeatures(Game g,UUID actor,ActionSearch.Answer answer) {
        double[] x=new double[ACTION_SIZE];x[0]=1;
        if(Boolean.FALSE.equals(answer.value())) x[1]=1;
        if(Boolean.TRUE.equals(answer.value())) x[2]=1;
        if(answer.action().equals("sendPlayerUUID")) {
            var object=g.getObject(UUID.fromString(answer.value().toString()));
            if(object!=null) {
                x[3]=actor.equals(g.getControllerId(object.getId()))?1:0;
                x[4]=x[3]==0?1:0;
                if(g.getPlayer(actor).getHand().contains(object.getId())) {
                    if(object.isLand(g)) x[5]=1;else x[6]=1;
                }
            }
        }
        if(answer.value() instanceof Number n) x[7]=Math.max(-1,Math.min(1,n.doubleValue()/10));
        return x;
    }
    static double prior(Game g,UUID actor,ActionSearch.Answer answer) {
        double[] x=actionFeatures(g,actor,answer),w=PRIORS.get();double sum=0;
        for(int i=0;i<ACTION_SIZE;i++) sum+=x[i]*w[i];
        return sum;
    }
    static double[] features(Game g,UUID observer) {
        double[] x=new double[FEATURES];x[0]=1;
        for(var p:g.getPlayers().values()) {
            double sign=p.getId().equals(observer)?1:-1;
            x[1]+=sign*Math.max(-100,Math.min(100,p.getLife()))/20.;
            x[2]+=sign*p.getHand().size()/7.;
            x[3]+=sign*p.getGraveyard().size()/20.;
            x[p.getId().equals(observer)?12:13]=Math.max(-100,Math.min(100,p.getLife()))/20.;
        }
        for(Permanent p:g.getBattlefield().getAllActivePermanents()) {
            double sign=observer.equals(p.getControllerId())?1:-1;
            if(p.isLand(g)) {x[4]+=sign/6.;if(!p.isTapped()) x[5]+=sign/6.;}
            else x[6]+=sign*(2+Math.min(12,p.getManaValue()))/20.;
            if(p.isCreature(g)) {
                double power=Math.max(0,p.getPower().getValue());
                x[observer.equals(p.getControllerId())?14:15]+=1./6.;
                if(!p.getAbilities().getEvasionAbilities().isEmpty())
                    x[observer.equals(p.getControllerId())?16:17]+=power/20.;
                x[7]+=sign*power/20.;x[8]+=sign*Math.max(0,p.getToughness().getValue()-p.getDamage())/20.;
                if(!p.isTapped()) x[9]+=sign*power/20.;
                if(p.isTapped()) x[10]+=sign/6.;
            }
        }
        x[11]=observer.equals(g.getActivePlayerId())?1:-1;
        for(int i=1;i<x.length;i++) x[i]=Math.max(-4,Math.min(4,x[i]));
        return x;
    }
    static double value(Game g,UUID observer) {
        return value(features(g,observer));
    }
    static double value(double[] x) {
        double[] w=WEIGHTS.get(),r=RESIDUAL.get();double sum=0;
        for(int i=0;i<SIZE;i++) sum+=x[i]*w[i];
        for(int h=0;h<HIDDEN;h++) {
            if(r[HIDDEN*FEATURES+HIDDEN+h]==0) continue;
            double hidden=r[HIDDEN*FEATURES+h];
            for(int i=0;i<FEATURES;i++) hidden+=x[i]*r[h*FEATURES+i];
            sum+=Math.tanh(hidden)*r[HIDDEN*FEATURES+HIDDEN+h];
        }
        return 20*Math.tanh(sum);
    }
}
