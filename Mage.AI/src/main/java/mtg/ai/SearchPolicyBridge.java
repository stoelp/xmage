package mtg.ai;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import com.google.gson.JsonObject;

/** Deadline-bound predictions from frozen models; reply routing remains session-local. */
final class SearchPolicyBridge {
    private static final boolean CACHE_ENABLED=!"0".equals(System.getenv("MTG_AI_SEARCH_JVM_POLICY_CACHE"));
    private final Consumer<Map<String,Object>> sender;
    private final Cache cache;
    private final List<UUID> modelIds;
    private final boolean binary;
    SearchPolicyBridge(Consumer<Map<String,Object>> sender) {
        this(sender,new Cache(CACHE_ENABLED?4096:0,1_048_576),List.of(UUID.randomUUID(),UUID.randomUUID()));
    }
    SearchPolicyBridge(Consumer<Map<String,Object>> sender,Cache cache,List<UUID> modelIds) {
        this(sender,cache,modelIds,false);
    }
    SearchPolicyBridge(Consumer<Map<String,Object>> sender,Cache cache,List<UUID> modelIds,boolean binary) {
        this.sender=sender;this.cache=cache;this.modelIds=List.copyOf(modelIds);this.binary=binary;
    }
    record Prediction(double value,double[] priors) {
        Prediction copy() {return new Prediction(value,priors.clone());}
    }
    private record Input(int buckets,String kind,int[][] vectors) {}
    private record Key(UUID model,Input input,int hash,int weight) {
        Key(UUID model,Input input) {
            this(model,input,31*(31*(31*model.hashCode()+input.buckets)+input.kind.hashCode())+Arrays.deepHashCode(input.vectors),
                weight(input.vectors));
        }
        private static int weight(int[][] vectors) {
            int weight=2*vectors.length;
            for(var row:vectors) weight+=row.length;
            return weight;
        }
        @Override public int hashCode() {return hash;}
        @Override public boolean equals(Object other) {
            return other instanceof Key key && hash==key.hash && model.equals(key.model)
                && input.buckets==key.input.buckets && input.kind.equals(key.input.kind)
                && Arrays.deepEquals(input.vectors,key.input.vectors);
        }
    }
    static final class Stats {
        private final LongAdder hits=new LongAdder(), avoided=new LongAdder(), sent=new LongAdder(), observations=new LongAdder();
        Map<String,Object> snapshot() {
            return EngineMain.map("hitObservations",hits.sum(),"avoidedBridgeBatches",avoided.sum(),
                "bridgeBatches",sent.sum(),"bridgeObservations",observations.sum());
        }
    }
    interface Evaluator { List<Prediction> evaluate(List<Map<String,Object>> observations,long deadline); }
    private final Map<String,CompletableFuture<JsonObject>> pending=new ConcurrentHashMap<>();
    static final class Cache {
        private final int maxEntries,maxWeight;
        // Bound both the entry count and retained feature/score data across all models.
        private final Map<Key,Prediction> entries=new LinkedHashMap<>(16,.75f,true);
        private int weight;
        Cache(int maxEntries,int maxWeight) {this.maxEntries=maxEntries;this.maxWeight=maxWeight;}
        static Cache shared() {return new Cache(CACHE_ENABLED?16_384:0,4_194_304);}
        private synchronized Prediction lookup(Key key) {return entries.get(key);}
        private synchronized void remember(List<Key> keys,List<Prediction> predictions,long deadline) {
            for(int i=0;i<keys.size() && System.nanoTime()<deadline;i++) {
                Key key=keys.get(i);
                if(key.weight>maxWeight) continue;
                if(entries.putIfAbsent(key,predictions.get(i).copy())==null) weight+=key.weight;
            }
            var iterator=entries.keySet().iterator();
            while(entries.size()>maxEntries || weight>maxWeight) {
                weight-=iterator.next().weight;iterator.remove();
            }
        }
    }
    void complete(JsonObject reply) {
        var future=pending.get(reply.get("id").getAsString());
        if(future!=null) future.complete(reply);
    }
    static Map<String,Object> pack(Map<String,Object> row,int buckets) {
        return pack(input(row,buckets),false);
    }
    private static Input input(Map<String,Object> row,int buckets) {
        String kind=String.valueOf(row.get("kind"));
        if(!kind.equals("value") && !kind.equals("policy"))
            throw new SearchLeafBridge.Failure("Invalid policy search observation kind");
        var vectors=SparseFeatureVector.rows(row,buckets).toArray(int[][]::new);
        return new Input(buckets,kind,vectors);
    }
    private static Map<String,Object> pack(Input input,boolean binary) {
        int buckets=input.buckets;
        var vectors=Arrays.asList(input.vectors);
        Object ids=binary?SparseFeatureVector.packBytes(vectors):SparseFeatureVector.pack(vectors);
        if(input.kind.equals("value")) return EngineMain.map("kind","valueVector","buckets",buckets,"ids",ids);
        var packed=EngineMain.map("kind","policyVector","buckets",buckets,"ids",ids,"head",SparseFeatureVector.HEAD,
            "rowLengths",vectors.stream().map(v -> v.length).toList(),"groupSizes",Collections.nCopies(vectors.size()-1,1));
        for(int i=1;i<vectors.size();i++) {
            var vector=vectors.get(i);
            if(vector.length>0 && vector[vector.length-1]>=buckets) {packed.put(PlanHints.KEY,true);break;}
        }
        return packed;
    }
    private static void checkDeadline(long deadline) {
        if(System.nanoTime()>=deadline) throw new ActionSearch.Cut("leaf_time_limit");
        if(Thread.currentThread().isInterrupted()) throw new SearchLeafBridge.Failure("Policy search interrupted");
    }
    List<Prediction> evaluate(int slot,List<Map<String,Object>> rows,long deadline,int buckets,UUID observer,Stats stats) {
        if(rows.isEmpty() || rows.size()>64) throw new SearchLeafBridge.Failure("Invalid policy search batch size");
        checkDeadline(deadline);
        var results=new Prediction[rows.size()];
        var wireRows=new ArrayList<Map<String,Object>>(rows.size());
        var counts=new ArrayList<Integer>(rows.size());
        var misses=new ArrayList<Integer>(rows.size());
        var keys=new ArrayList<Key>();
        UUID model=modelIds.get(slot);
        int index=0;
        for(var row:rows) {
            if(row.containsKey(DeckContext.KEY)) {
                var prompt=(Map<?,?>)row.get("prompt");
                var decision=(Map<?,?>)prompt.get("engineDecision");
                if(!observer.equals(decision.get("observerId"))) {
                    row=new LinkedHashMap<>(row);row.remove(DeckContext.KEY);
                }
            }
            Input input=input(row,buckets);
            Key key=cache.maxEntries>0?new Key(model,input):null;
            Prediction hit=key==null?null:cache.lookup(key);
            if(hit==null) {
                misses.add(index);
                counts.add(((List<?>)row.get("answers")).size());
                wireRows.add(pack(input,binary));
                if(key!=null) keys.add(key);
            } else results[index]=hit.copy();
            index++;
            checkDeadline(deadline);
        }
        stats.hits.add(rows.size()-misses.size());
        if(misses.isEmpty()) {
            stats.avoided.increment();
            return Arrays.asList(results);
        }
        String id=UUID.randomUUID().toString();
        var future=new CompletableFuture<JsonObject>();pending.put(id,future);
        try {
            var frame=EngineMain.map("type",binary?"searchPolicyBinary":"searchPolicy","schemaVersion",1,"id",id,"slot",slot,
                "observations",wireRows,
                "remainingMs",Math.max(0.,(deadline-System.nanoTime())/1000000.));
            checkDeadline(deadline);
            sender.accept(frame);
            stats.sent.increment();stats.observations.add(misses.size());
            var reply=future.get(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
            var predictions=decode(reply,counts);
            checkDeadline(deadline);
            if(!keys.isEmpty()) cache.remember(keys,predictions,deadline);
            for(int i=0;i<misses.size();i++) results[misses.get(i)]=predictions.get(i);
            checkDeadline(deadline);
            return Arrays.asList(results);
        } catch(TimeoutException ex) {throw new ActionSearch.Cut("leaf_time_limit");}
        catch(InterruptedException ex) {Thread.currentThread().interrupt();throw new SearchLeafBridge.Failure("Policy search interrupted");}
        catch(ExecutionException | RuntimeException ex) {throw new SearchLeafBridge.Failure("Policy search protocol: "+ex);}
        finally {pending.remove(id);}
    }
    static List<Prediction> decode(JsonObject reply,List<Integer> counts) {
        if(reply.has("timedOut")) {
            var timeout=reply.get("timedOut");
            if(!timeout.isJsonPrimitive() || !timeout.getAsJsonPrimitive().isBoolean())
                throw new SearchLeafBridge.Failure("Invalid policy search timeout flag");
            if(timeout.getAsBoolean()) throw new ActionSearch.Cut("leaf_time_limit");
        }
        if(reply.has("error")) throw new SearchLeafBridge.Failure("Policy search evaluator: "+reply.get("error").getAsString());
        var predictions=reply.getAsJsonArray("predictions");
        if(predictions==null || predictions.size()!=counts.size()) throw new SearchLeafBridge.Failure("Policy search count mismatch");
        var result=new ArrayList<Prediction>();
        for(int i=0;i<counts.size();i++) {
            var p=predictions.get(i).getAsJsonObject();
            if(!p.has("value") || !p.get("value").isJsonPrimitive() || !p.get("value").getAsJsonPrimitive().isNumber())
                throw new SearchLeafBridge.Failure("Invalid policy search value");
            double value=p.get("value").getAsDouble();
            var priors=p.getAsJsonArray("priors");int count=counts.get(i);
            if(!Double.isFinite(value) || Math.abs(value)>1 || priors==null || priors.size()!=count)
                throw new SearchLeafBridge.Failure("Invalid policy search prediction");
            double[] scores=new double[count];
            for(int j=0;j<count;j++) {
                if(!priors.get(j).isJsonPrimitive() || !priors.get(j).getAsJsonPrimitive().isNumber())
                    throw new SearchLeafBridge.Failure("Invalid policy search prior");
                scores[j]=priors.get(j).getAsDouble();
                if(!Double.isFinite(scores[j])) throw new SearchLeafBridge.Failure("Nonfinite policy search prior");
            }
            result.add(new Prediction(value,scores));
        }
        return result;
    }
}
