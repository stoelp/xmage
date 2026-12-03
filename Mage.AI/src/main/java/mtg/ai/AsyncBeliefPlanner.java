package mtg.ai;

import java.util.*;
import java.util.function.BooleanSupplier;

/** Coordinator-owned continuations; workers only replay isolated private worlds. */
final class AsyncBeliefPlanner {
    final InformationSetMcts search;
    final Map<String,Session> sessions=new LinkedHashMap<>();
    final Set<SearchTree.Leaf> leaves=new LinkedHashSet<>();
    final Set<ActionSearch.Fork> policies=new LinkedHashSet<>();
    final Map<SearchTree.Leaf,Session> leafOwners=new IdentityHashMap<>();
    final Map<ActionSearch.Fork,Session> policyOwners=new IdentityHashMap<>();
    Session current;
    int submitted,completed,waits;
    static final class Await extends Error {
        final BooleanSupplier ready;
        Await(BooleanSupplier ready) {super(null,null,false,false);this.ready=ready;}
    }
    static final class Session {
        final ActionSearch.Fork fork;
        final int sample,maximumDepth;
        final boolean retried;
        final ActionSearch.Budget share;
        final BeliefBudgetDiagnostics.Attempt attempt;
        int progressAtCall;
        boolean progressed;
        ActionSearch.Cut inferenceFailure;
        final Map<SearchTree.CacheKey,Object> failures=new HashMap<>();
        BooleanSupplier ready=() -> true;
        int limit=1,completedDepth;
        ActionSearch.Answer best;
        boolean branched,closed;
        Session(ActionSearch.Fork fork,int sample,int maximumDepth,boolean retried,ActionSearch.Budget share,
                BeliefBudgetDiagnostics.Attempt attempt,boolean branched) {
            this.fork=fork;this.sample=sample;this.maximumDepth=maximumDepth;this.retried=retried;this.share=share;
            this.attempt=attempt;this.branched=branched;
        }
    }
    record Request(SearchTree.World world,int depth,SearchTree.Belief belief) {
        SearchTree.CacheKey key() {return new SearchTree.CacheKey(depth,world.sample(),List.copyOf(world.path()),belief);}
    }
    AsyncBeliefPlanner(InformationSetMcts search) {this.search=search;}
    boolean pending(String information) {return sessions.containsKey(information);}
    boolean ready(String information) {
        var session=sessions.get(information);
        return session==null || session.inferenceFailure!=null || System.nanoTime()>=session.share.deadline || session.ready.getAsBoolean();
    }
    int inferenceCapacity() {return Math.max(search.batchSize*2,search.parallel.capacity*search.batchSize);}
    boolean enqueuePolicy(ActionSearch.Fork fork) {
        if(fork.pendingPolicy==null || policies.contains(fork)) return true;
        if(policies.size()>=inferenceCapacity()) return false;
        policies.add(fork);
        if(current!=null) policyOwners.putIfAbsent(fork,current);
        return true;
    }
    Object request(Request request) {
        var key=request.key();Object value=search.planner.cachedReplay(key);
        if(value!=null) return value;
        if(current.failures.containsKey(key)) {
            value=current.failures.get(key);
            if(value instanceof ActionSearch.RollbackCycle cycle) throw cycle;
            return value;
        }
        if(search.parallel.beliefPending.containsKey(key)) return InformationSetMcts.PENDING;
        if(current.share.nodes>=current.share.max || search.budget.nodes>=search.budget.max)
            throw new ActionSearch.Cut("node_limit");
        if(search.parallel.submitBelief(key,search,current)) submitted++;
        return InformationSetMcts.PENDING;
    }
    Object replay(SearchTree.World world,int depth,SearchTree.Belief belief) {
        current.attempt.lastOperation="replay";
        var request=new Request(world,depth,belief);Object value=request(request);
        if(value==InformationSetMcts.PENDING) {
            var key=request.key();boolean submitted=search.parallel.beliefPending.containsKey(key);
            throw new Await(() -> submitted?!search.parallel.beliefPending.containsKey(key):search.parallel.hasCapacity());
        }
        if(value instanceof ActionSearch.Fork fork) {
            search.planningBranched=true;
            if(fork.pendingPolicy!=null) {
                enqueuePolicy(fork);
                throw new Await(() -> fork.pendingPolicy==null || !policies.contains(fork) && policies.size()<inferenceCapacity());
            }
        }
        return value;
    }
    /** Dispatch a bounded independent replay wave before yielding, not one job per continuation. */
    void prefetch(List<Request> requests) {
        var waiting=new HashSet<SearchTree.CacheKey>();boolean unsent=false;
        for(var request:requests) {
            Object value;
            try {value=request(request);} catch(ActionSearch.RollbackCycle cycle) {continue;}
            if(value==InformationSetMcts.PENDING) {
                if(search.parallel.beliefPending.containsKey(request.key())) waiting.add(request.key());else unsent=true;
            } else if(value instanceof ActionSearch.Fork fork && fork.pendingPolicy!=null) enqueuePolicy(fork);
            else if(value==null) throw new ActionSearch.Cut("incomplete_belief_prefetch");
        }
        if(!waiting.isEmpty() || unsent) {
            boolean capacityWait=unsent;
            throw new Await(() -> waiting.stream().anyMatch(k -> !search.parallel.beliefPending.containsKey(k))
                || capacityWait && search.parallel.hasCapacity());
        }
    }
    void evaluate(List<SearchTree.Leaf> batch) {
        boolean missing=false,capacityWait=false;
        for(var leaf:batch) if(leaf.value==null) {
            missing=true;
            if(leaves.contains(leaf)) continue;
            if(leaves.size()>=inferenceCapacity()) {capacityWait=true;continue;}
            leaves.add(leaf);leafOwners.put(leaf,current);
        }
        if(missing) {
            current.attempt.lastOperation="leaf_inference";boolean full=capacityWait;
            throw new Await(() -> batch.stream().allMatch(l -> l.value!=null) || full && leaves.size()<inferenceCapacity());
        }
    }
    void leafBatch(List<SearchTree.Leaf> batch,long elapsed) {
        var owners=new IdentityHashMap<Session,Integer>();int count=0;
        for(var leaf:batch) {
            var owner=leafOwners.remove(leaf);
            if(owner!=null) {owners.merge(owner,1,Integer::sum);count++;}
            leaves.remove(leaf);
        }
        if(count>0) {
            search.beliefLeafBatches++;search.peakBeliefLeafBatch=Math.max(search.peakBeliefLeafBatch,count);
            search.measuredBeliefInferenceNanos+=elapsed;search.measuredBeliefInferenceBatches++;
            for(var entry:owners.entrySet()) if(!entry.getKey().closed)
                entry.getKey().attempt.inferenceNanos+=elapsed*entry.getValue()/batch.size();
        }
    }
    void resolvedPolicies() {
        policies.removeIf(fork -> {
            if(fork.pendingPolicy!=null) return false;
            policyOwners.remove(fork);return true;
        });
    }
    boolean failLeaves(List<SearchTree.Leaf> batch,ActionSearch.Cut failure) {
        if(batch.isEmpty() || batch.stream().anyMatch(leaf -> !leafOwners.containsKey(leaf))) return false;
        for(var leaf:batch) {
            var owner=leafOwners.remove(leaf);leaves.remove(leaf);
            if(!owner.closed) owner.inferenceFailure=failure;
        }
        search.beliefBudget.increment("asyncInferenceFailures");return true;
    }
    boolean failPolicies(List<ActionSearch.Fork> batch,ActionSearch.Cut failure) {
        if(batch.isEmpty() || batch.stream().anyMatch(fork -> !policyOwners.containsKey(fork))) return false;
        for(var fork:batch) {
            var owner=policyOwners.remove(fork);policies.remove(fork);
            if(!owner.closed) owner.inferenceFailure=failure;
        }
        search.beliefBudget.increment("asyncInferenceFailures");return true;
    }
    ActionSearch.Answer plan(ActionSearch.Fork offered,int sample,int pendingWarmupTasks,int planDepth) {
        var cached=search.opposingPlans.get(offered.information);
        if(cached!=null) {
            search.beliefBudget.increment(cached.isPresent()?"cachedCompletedPlanReuses":"cachedIncompletePlanReuses");
            return cached.orElse(null);
        }
        Session session=sessions.get(offered.information);
        if(session==null) {
            var deferred=search.deferredPlans.remove(offered.information);boolean retried=deferred!=null;
            if(!search.withinDeadline() || !search.available() && !retried) {
                search.budget.failures.merge(search.withinDeadline()?"node_limit":"time_limit",1,Integer::sum);
                search.beliefBudget.closeDeferred(offered.information,"deferredParentExhaustedPlans");
                search.opposingPlans.put(offered.information,Optional.empty());return null;
            }
            var fork=retried?deferred.fork():offered;if(retried) sample=deferred.sample();
            if(retried) search.beliefBudget.retry(fork.information);else search.opponentPlans++;
            int kind=search.planningKinds.getOrDefault(fork.information,0);
            var progress=search.replyProgress.get(new InformationSetMcts.BeliefComparisonKey(fork.information,fork.actor,
                sample,1,List.copyOf(fork.trace),List.copyOf(fork.choices)));
            double unfinished=progress==null?1.:Math.max(1,2*fork.choices.size()-2*progress.index-(progress.leftDone?1:0))/(2.*fork.choices.size());
            var allowance=search.planningShare(pendingWarmupTasks,retried,new InformationSetMcts.PlanningKey(fork.choices.size(),kind),unfinished);
            // Synchronous wall slices prevent coordinator monopolization. Here
            // bounded queues, per-plan node shares and ready-task rotation do
            // that job: waiting for a worker/inference must not exhaust a slice
            // while the parent still has time. Keep the hard parent deadline.
            int millis=Math.max(1,(int)Math.ceil((search.budget.deadline-System.nanoTime())/1000000.));
            var share=search.budget.share(allowance.max,millis);
            long now=System.nanoTime();
            var attempt=new BeliefBudgetDiagnostics.Attempt(now,share.deadline,search.budget.deadline,
                retried?now-deferred.started():0,fork.choices.size(),retried);
            session=new Session(fork,sample,retried?1:planDepth,retried,share,attempt,kind==2);
            sessions.put(fork.information,session);
            search.beliefBudget.increment(kind==2?"branchingPlanShares":kind==1?"leafPlanShares":"unknownPlanShares");
            if(unfinished<1.) search.beliefBudget.increment("remainingWorkShares");
        }
        long started=System.nanoTime();current=session;session.progressAtCall=search.replyProgressVersion;
        search.beliefAttempt=session.attempt;search.planningBranched=session.branched;
        try {
            if(session.inferenceFailure!=null) throw session.inferenceFailure;
            if(System.nanoTime()>=session.share.deadline) throw new ActionSearch.Cut("time_limit");
            while(session.limit<=session.maximumDepth) {
                var next=search.beliefReply(session.fork,session.sample,session.share,session.limit,Math.max(1,search.batchSize/2));
                if(next==null) break;
                session.best=next;session.completedDepth=session.limit;
                if(session.limit==1 && !session.retried) {
                    var measured=new InformationSetMcts.PlanningCost(session.share.nodes,System.nanoTime()-session.attempt.started,1);
                    search.planningCosts.merge(new InformationSetMcts.PlanningKey(session.fork.choices.size(),search.planningBranched?2:1),
                        measured,(a,b) -> new InformationSetMcts.PlanningCost(a.nodes()+b.nodes(),a.nanos()+b.nanos(),a.observations()+b.observations()));
                }
                session.limit++;
            }
            return finish(session,false);
        } catch(Await wait) {
            session.ready=wait.ready;waits++;search.beliefBudget.increment("asyncPlanningWaits");return null;
        } catch(InformationSetMcts.PlanningYield yield) {
            session.ready=() -> true;search.beliefBudget.increment("cooperativeYields");return null;
        } catch(ActionSearch.Cut cut) {
            session.share.failures.merge(cut.reason,1,Integer::sum);
            session.attempt.incompletePhase=session.attempt.phase;
            if(session.best!=null) search.incompleteBeliefDeepenings++;
            return finish(session,false);
        } finally {
            session.branched=search.planningBranched;
            session.progressed|=search.replyProgressVersion>session.progressAtCall;
            search.beliefPlanningNanos+=System.nanoTime()-started;
            search.beliefAttempt=null;current=null;
        }
    }
    ActionSearch.Answer finish(Session session,boolean cancelled) {
        session.closed=true;sessions.remove(session.fork.information);search.parallel.cancelBelief(session);
        long now=System.nanoTime();session.share.failures.forEach((k,v) -> search.budget.failures.merge(k,v,Integer::sum));
        search.beliefBudget.record(session.share.max,session.share.nodes,session.share.deadline-now,
            search.budget.deadline-now,search.budget.max-search.budget.nodes,session.completedDepth,session.share.failures,false);
        search.beliefBudget.recordAttempt(session.attempt,now,session.completedDepth);
        if(cancelled) {search.beliefBudget.increment("asyncPlansCancelled");return null;}
        boolean branched=session.branched || search.planningBranched;
        int kind=branched?2:session.completedDepth>0?1:search.planningKinds.getOrDefault(session.fork.information,0);
        search.planningKinds.put(session.fork.information,kind);
        boolean structural=session.share.failures.keySet().stream().anyMatch(k ->
            k.equals("path_mismatch") || k.equals("prefix_mismatch") || k.equals("unsupported_followup_menu"));
        boolean progressed=session.progressed || search.replyProgressVersion>session.progressAtCall;
        boolean exhausted=session.share.nodes>=session.share.max || now>=session.share.deadline;
        boolean resource=session.share.failures.keySet().stream().anyMatch(k ->
            k.equals("time_limit") || k.equals("leaf_time_limit") || k.equals("node_limit"));
        if(session.best==null && !structural && exhausted && resource && search.withinDeadline()
                && search.available() && (!session.retried || progressed)) {
            search.recordIncompletePlanningCost(new InformationSetMcts.PlanningKey(session.fork.choices.size(),kind),
                session.share.nodes,now-session.attempt.started);
            search.deferredPlans.put(session.fork.information,new InformationSetMcts.DeferredPlan(session.fork,session.sample));
            search.beliefBudget.defer(session.fork.information);return null;
        }
        if(session.best!=null) {
            if(session.retried) search.beliefBudget.increment("recoveredIncompletePlans");
            search.completedBeliefPlans++;if(session.completedDepth<search.depth) search.shallowBeliefPlans++;
            search.minimumBeliefPlanDepth=search.minimumBeliefPlanDepth==0?session.completedDepth:Math.min(search.minimumBeliefPlanDepth,session.completedDepth);
            search.maximumBeliefPlanDepth=Math.max(search.maximumBeliefPlanDepth,session.completedDepth);
        }
        search.replyProgress.keySet().removeIf(k -> k.information().equals(session.fork.information));
        search.opposingPlans.put(session.fork.information,Optional.ofNullable(session.best));return session.best;
    }
    void close() {
        for(var session:new ArrayList<>(sessions.values())) {session.attempt.incompletePhase="search_stopped";finish(session,true);}
    }
}
