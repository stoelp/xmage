package mtg.ai;

import java.util.*;

/** Planner disposition and attributed root-round costs, never search values or confidence. */
final class BeliefBudgetDiagnostics {
    final Map<String,Integer> counts=new TreeMap<>();
    final List<Map<String,Object>> incompleteExamples=new ArrayList<>();
    // Information-set keys stay internal; only aggregate disposition counts escape.
    final Map<String,String> deferred=new HashMap<>();
    final Map<String,Integer> roundCounts=new TreeMap<>(),roundNodes=new TreeMap<>(),roundValues=new TreeMap<>();
    final Map<String,Long> roundWork=new TreeMap<>(),roundLifetime=new TreeMap<>();
    long sharedRootLeafNanos;
    // Bounded numeric diagnostics only: no information-set keys, paths or labels.
    final Map<String,Long> attemptNanos=new TreeMap<>();
    final Map<String,Integer> incompletePhases=new TreeMap<>();
    final List<Map<String,Object>> attemptExamples=new ArrayList<>();
    static final class Attempt {
        final long started,localAllowance,parentAllowance,deferredWait;
        final int replies;
        final boolean retried;
        long replayNanos,inferenceNanos;
        String phase="prefetch_initial",lastOperation="none",incompletePhase;
        Attempt(long started,long localDeadline,long parentDeadline,long deferredWait,int replies,boolean retried) {
            this.started=started;this.localAllowance=Math.max(0,localDeadline-started);
            this.parentAllowance=Math.max(0,parentDeadline-started);this.deferredWait=Math.max(0,deferredWait);
            this.replies=replies;this.retried=retried;
        }
        Map<String,Object> snapshot(long now,int completedDepth) {
            var result=new LinkedHashMap<String,Object>();
            result.put("localAllowanceMs",localAllowance/1000000.);
            result.put("parentAllowanceMs",parentAllowance/1000000.);
            result.put("deferredWaitMs",deferredWait/1000000.);
            long elapsed=Math.max(0,now-started);
            result.put("elapsedMs",elapsed/1000000.);result.put("replayMs",replayNanos/1000000.);
            result.put("leafInferenceMs",inferenceNanos/1000000.);
            result.put("unattributedMs",Math.max(0,elapsed-replayNanos-inferenceNanos)/1000000.);
            result.put("replyCount",replies);result.put("retried",retried);result.put("completedDepth",completedDepth);
            result.put("incompletePhase",incompletePhase==null?"none":incompletePhase);
            // Last measured operation is not proof that it caused expiry.
            result.put("lastMeasuredOperation",lastOperation);
            return Collections.unmodifiableMap(result);
        }
    }
    void recordAttempt(Attempt attempt,long now,int completedDepth) {
        if(attempt==null) return;
        increment("attemptsWithTiming");
        long elapsed=Math.max(0,now-attempt.started);
        attemptNanos.merge("elapsed",elapsed,Long::sum);
        attemptNanos.merge("replay",attempt.replayNanos,Long::sum);
        attemptNanos.merge("leafInference",attempt.inferenceNanos,Long::sum);
        attemptNanos.merge("unattributed",Math.max(0,elapsed-attempt.replayNanos-attempt.inferenceNanos),Long::sum);
        attemptNanos.merge("deferredWait",attempt.deferredWait,Long::sum);
        attemptNanos.merge("localAllowance",attempt.localAllowance,Long::sum);
        if(attempt.incompletePhase!=null) incompletePhases.merge(attempt.incompletePhase,1,Integer::sum);
        if(attemptExamples.size()<4) attemptExamples.add(attempt.snapshot(now,completedDepth));
        else increment("omittedAttemptExamples");
    }
    void increment(String key) {counts.merge(key,1,Integer::sum);}
    void defer(String information) {
        increment("deferredIncompletePlans");deferred.put(information,"pendingDeferredPlans");
    }
    void retry(String information) {
        increment("retriedIncompletePlans");deferred.put(information,"retriedIncompletePlans");
    }
    void closeDeferred(String information,String disposition) {
        // A cancelled pair can share its plan with another live pair. A later
        // retry supersedes this note; the last live owner can also expire.
        if(deferred.containsKey(information) && !deferred.get(information).equals("retriedIncompletePlans"))
            deferred.put(information,disposition);
    }
    void round(boolean completed,boolean discovery,int nodes,int values,long work,long lifetime) {
        String key=(completed?"completed":"aborted")+(discovery?"Discovery":"Preference");
        roundCounts.merge(key,1,Integer::sum);roundNodes.merge(key,nodes,Integer::sum);
        roundValues.merge(key,values,Integer::sum);roundWork.merge(key,work,Long::sum);
        roundLifetime.merge(key,lifetime,Long::sum);
    }
    static Map<String,Double> millis(Map<String,Long> nanos) {
        var result=new TreeMap<String,Double>();nanos.forEach((k,v) -> result.put(k,v/1000000.));return result;
    }
    Map<String,Object> roundCostDto() {
        return Map.of("schemaVersion",1,"scope","selected_depth_pass_root_round_cost",
            "rounds",Map.copyOf(roundCounts),"replayNodes",Map.copyOf(roundNodes),
            "worldValues",Map.copyOf(roundValues),"attributedWorkMs",millis(roundWork),
            "lifetimeMs",millis(roundLifetime),"sharedRootLeafEvaluationMs",sharedRootLeafNanos/1000000.);
    }
    void record(int nodeLimit,int nodes,long localRemaining,long parentRemaining,int parentNodes,
                int completedDepth,Map<String,Integer> failures) {
        record(nodeLimit,nodes,localRemaining,parentRemaining,parentNodes,completedDepth,failures,false);
    }
    void record(int nodeLimit,int nodes,long localRemaining,long parentRemaining,int parentNodes,
                int completedDepth,Map<String,Integer> failures,boolean yielded) {
        increment("plans");
        if(completedDepth>0) {increment("plansWithCompletedDepth");return;}
        if(yielded) {increment("plansYieldedCooperatively");return;}
        increment("plansWithoutCompletedDepth");
        boolean parentCapacity=parentRemaining>0 && parentNodes>0;
        if(parentCapacity) {
            increment("failedPlansWithParentCapacity");
            if(localRemaining<=0) increment("localTimeExpiredWithParentCapacity");
            if(nodes>=nodeLimit) increment("localNodesExhaustedWithParentCapacity");
        }
        if(incompleteExamples.size()>=4) return;
        var example=new LinkedHashMap<String,Object>();
        example.put("nodeLimit",nodeLimit);example.put("nodes",nodes);
        example.put("localTimeExpired",localRemaining<=0);
        example.put("parentRemainingMs",Math.max(0,parentRemaining)/1000000.);
        example.put("parentRemainingNodes",Math.max(0,parentNodes));
        example.put("failures",Map.copyOf(failures));
        incompleteExamples.add(Collections.unmodifiableMap(example));
    }
    Map<String,Object> dto() {
        var snapshot=new TreeMap<>(counts);
        snapshot.putIfAbsent("deferredIncompletePlans",0);snapshot.putIfAbsent("retriedIncompletePlans",0);
        for(String key:List.of("pendingDeferredPlans","deferredCancelledPlans",
                "deferredParentExhaustedPlans","deferredSearchStoppedPlans")) snapshot.put(key,0);
        for(String disposition:deferred.values()) if(!disposition.equals("retriedIncompletePlans"))
            snapshot.merge(disposition,1,Integer::sum);
        return Map.of("schemaVersion",1,"scope","selected_depth_pass_opposing_planner_attempts",
            "counts",Map.copyOf(snapshot),"incompleteExamples",List.copyOf(incompleteExamples),
            "attemptTimingMs",millis(attemptNanos),"incompletePhases",Map.copyOf(incompletePhases),
            "attemptExamples",List.copyOf(attemptExamples));
    }
}
