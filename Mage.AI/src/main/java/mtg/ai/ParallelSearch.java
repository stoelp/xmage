package mtg.ai;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded simulation/inference pipeline. Only the coordinator publishes results. */
final class ParallelSearch implements AutoCloseable {
    final ExecutorService simulations,inference;
    SearchThreadProfile profile=new SearchThreadProfile("1".equals(System.getenv("MTG_AI_SEARCH_PROFILE_THREADS")));
    final int capacity;
    final ExecutorActivity activity;
    /** Integrates actual running slots, including unfinished/cancelled tasks. */
    static final class ExecutorActivity {
        final int workers;final boolean enabled;
        long start=System.nanoTime(),last=start,busy;int running;
        ExecutorActivity(int workers,boolean enabled) {this.workers=workers;this.enabled=enabled;}
        synchronized void change(int delta) {
            if(!enabled) return;
            long now=System.nanoTime();busy+=(now-last)*running;last=now;running+=delta;
        }
        synchronized void reset() {start=last=System.nanoTime();busy=0;}
        synchronized Map<String,Object> snapshot() {
            long now=System.nanoTime(),elapsed=now-start;
            long active=busy+(now-last)*running,total=elapsed*workers;
            return EngineMain.map("workers",workers,"windowMs",elapsed/1e6,
                "runningWorkerMs",active/1e6,"idleWorkerMs",Math.max(0,total-active)/1e6,
                "occupancy",total==0?0.:(double)active/total,"runningAtExit",running,
                "semantics","Executor task occupancy, including unfinished tasks; running is not CPU usage.");
        }
    }
    final double[] weights=SearchModel.WEIGHTS.get().clone(),residual=SearchModel.RESIDUAL.get().clone(),priors=SearchModel.PRIORS.get().clone();
    final SearchPolicyBridge.Evaluator policy=SearchModel.POLICY.get();
    final SearchLeafBridge.Evaluator leaves=SearchModel.LEAVES.get();
    final boolean proof=SearchModel.PROOF_ONLY.get();
    final int slot=ReplayFailureCapture.SLOT.get();
    int submitted,completed,peakPending;
    final Map<InformationSetMcts.ReplayKey,Future<Replay>> pending=new HashMap<>();
    record Replay(Object value,ActionSearch.Root root,ActionSearch.Budget budget,ActionSearch.PackageAttempt attempt) {
        Replay(Object value,ActionSearch.Root root,ActionSearch.Budget budget) {this(value,root,budget,null);}
    }
    record BeliefJob(Future<Replay> future,AsyncBeliefPlanner.Session owner) {}
    final Map<SearchTree.CacheKey,BeliefJob> beliefPending=new HashMap<>();
    boolean hasCapacity() {return pending.size()+beliefPending.size()<capacity;}

    ParallelSearch(int workers) {this(workers,true);}

    ParallelSearch(int workers,boolean deferInference) {
        capacity=workers*2;
        // XMage checks thread names before running state actions and triggers.
        activity=new ExecutorActivity(workers,profile.enabled);
        simulations=new ThreadPoolExecutor(workers,workers,0L,TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(),factory("AI-SIM-MAD-search",deferInference)) {
            @Override protected void beforeExecute(Thread thread,Runnable task) {
                super.beforeExecute(thread,task);activity.change(1);
            }
            @Override protected void afterExecute(Runnable task,Throwable error) {
                try {activity.change(-1);} finally {super.afterExecute(task,error);}
            }
        };
        // Policy and value requests are independent, deadline-bound bridge
        // calls. A single blocking bridge thread serialized them before the
        // Python batcher could even see both requests. Bound concurrency to
        // those two coordinator-owned waves; simulations remain independent.
        inference=Executors.newFixedThreadPool(policy==null?1:2,factory("search-inference",true));
    }
    private java.util.concurrent.ThreadFactory factory(String name,boolean deferInference) {
        var next=new java.util.concurrent.atomic.AtomicInteger();
        return work -> {
            var thread=new Thread(() -> {
                SearchModel.WEIGHTS.set(weights);SearchModel.RESIDUAL.set(residual);SearchModel.PRIORS.set(priors);
                SearchModel.POLICY.set(policy);SearchModel.LEAVES.set(leaves);SearchModel.PROOF_ONLY.set(proof);
                ReplayFailureCapture.SLOT.set(slot);
                ActionSearch.DEFER_LEAVES.set(deferInference);SearchModel.DEFER_PRIORS.set(deferInference);
                work.run();
            },name.equals("search-inference")?name:name+"-"+next.incrementAndGet());
            thread.setDaemon(true);return thread;
        };
    }
    boolean submit(InformationSetMcts.ReplayKey key,ActionSearch.Root root,UUID observer,int depth,
                   ActionSearch.Budget parent,SearchKnowledge.Constraints knowledge) {
        return submit(key,root,observer,depth,parent,knowledge,parent.deadline);
    }
    private static final ThreadLocal<AtomicBoolean> SIMULATION_STOP=new ThreadLocal<>();
    static boolean simulationCancelled() {
        var stop=SIMULATION_STOP.get();return stop!=null && stop.get();
    }
    <T> Future<T> simulate(Callable<T> work,BlockingQueue<Future<T>> ready) {
        var stop=new AtomicBoolean();
        var job=new FutureTask<T>(() -> {
            SIMULATION_STOP.set(stop);
            try {return work.call();} finally {SIMULATION_STOP.remove();}
        }) {
            @Override public boolean cancel(boolean interrupt) {
                // Interrupting an H2 NIO read closes the shared card DB channel.
                // Discard this result immediately; the worker stops at its next check.
                if(!super.cancel(false)) return false;
                stop.set(true);return true;
            }
            @Override protected void done() {if(ready!=null) ready.add(this);}
        };
        simulations.execute(job);return job;
    }
    boolean submit(InformationSetMcts.ReplayKey key,ActionSearch.Root root,UUID observer,int depth,
                   ActionSearch.Budget parent,SearchKnowledge.Constraints knowledge,long deadline) {
        return submit(key,root,observer,depth,parent,knowledge,deadline,null,null);
    }
    boolean submit(InformationSetMcts.ReplayKey key,ActionSearch.Root root,UUID observer,int depth,
                   ActionSearch.Budget parent,SearchKnowledge.Constraints knowledge,long deadline,
                   ActionSearch.PackageAttempt attempt,ActionSearch.CastCheckpoint checkpoint) {
        deadline=Math.min(deadline,parent.deadline);
        if(pending.containsKey(key)) return true;
        if(!hasCapacity() || parent.nodes>=parent.max || System.nanoTime()>=deadline) return false;
        var localRoot=root.workerCopy();
        var local=new ActionSearch.Budget(1,deadline);
        local.stablePriority=parent.stablePriority;local.stableStackIdentity=parent.stableStackIdentity;
        local.mergeUnchangedRollbacks=parent.mergeUnchangedRollbacks;local.castWitnesses=parent.castWitnesses;
        local.compareResolvedOutcomes=parent.compareResolvedOutcomes;local.priorityMenus=parent.priorityMenus;
        // Reserve before dispatch: speculative jobs must never exceed the global cap.
        parent.nodes++;
        long queued=System.nanoTime();var taskProfile=profile;
        pending.put(key,simulate(() -> taskProfile.measure("simulation",queued,() -> {
            Object value;
            try {value=ActionSearch.replay(localRoot,observer,key.path(),depth,local,
                1729L+104729L*key.sample(),knowledge,null,attempt,checkpoint);}
            catch(ActionSearch.RollbackCycle cycle) {value=null;}
            return new Replay(value,localRoot,local,attempt);
        }),null));
        submitted++;peakPending=Math.max(peakPending,pending.size()+beliefPending.size());return true;
    }
    boolean submitBelief(SearchTree.CacheKey key,InformationSetMcts search,AsyncBeliefPlanner.Session owner) {
        if(beliefPending.containsKey(key)) return true;
        if(!hasCapacity() || owner.share.nodes>=owner.share.max || search.budget.nodes>=search.budget.max
                || System.nanoTime()>=owner.share.deadline) return false;
        var root=search.root.workerCopy();var local=new ActionSearch.Budget(1,owner.share.deadline);
        local.stablePriority=owner.share.stablePriority;local.stableStackIdentity=owner.share.stableStackIdentity;
        local.mergeUnchangedRollbacks=owner.share.mergeUnchangedRollbacks;
        owner.share.nodes++;search.budget.nodes++;
        long queued=System.nanoTime();var taskProfile=profile;
        var future=simulate(() -> taskProfile.measure("simulation",queued,() -> {
            Object value;
            try {value=ActionSearch.replay(root,search.observer,key.path(),key.depth(),local,
                1729L+104729L*key.sample(),search.knowledge,key.belief());}
            catch(ActionSearch.RollbackCycle cycle) {value=cycle;}
            return new Replay(value,root,local);
        }),null);
        beliefPending.put(key,new BeliefJob(future,owner));
        peakPending=Math.max(peakPending,pending.size()+beliefPending.size());return true;
    }
    <T> Future<T> infer(java.util.function.Supplier<T> work) {
        long queued=System.nanoTime();var taskProfile=profile;
        var job=new FutureTask<T>(() -> taskProfile.measure("inference",queued,work)) {
            @Override public boolean cancel(boolean interrupt) {
                // Interrupting a lobby socket write closes the shared duel channel.
                // Discard the result; the running bridge call has its own deadline.
                return super.cancel(false);
            }
        };
        inference.execute(job);return job;
    }
    void cancelBelief(AsyncBeliefPlanner.Session owner) {
        beliefPending.entrySet().removeIf(entry -> {
            if(entry.getValue().owner()!=owner) return false;
            var future=entry.getValue().future();future.cancel(false);
            if(simulations instanceof ThreadPoolExecutor pool && future instanceof Runnable task) pool.remove(task);
            return true;
        });
    }
    static <T> T result(Future<T> future) {
        try {return future.get();}
        catch(InterruptedException ex) {Thread.currentThread().interrupt();throw new ActionSearch.Cut("time_limit");}
        catch(ExecutionException ex) {
            if(ex.getCause() instanceof Error error) throw error;
            if(ex.getCause() instanceof RuntimeException error) throw error;
            throw new IllegalStateException(ex.getCause());
        }
    }
    static void merge(ActionSearch.Budget parent,ActionSearch.Budget child) {
        child.failures.forEach((k,v) -> parent.failures.merge(k,v,Integer::sum));
        child.scriptedCompletionFailures.forEach((k,v) -> parent.scriptedCompletionFailures.merge(k,v,Integer::sum));
        child.replayMismatches.forEach((k,v) -> parent.replayMismatches.merge(k,v,Integer::sum));
        child.unsupportedMenus.forEach((k,v) -> parent.unsupportedMenus.merge(k,v,Integer::sum));
        child.replayMismatchReasons.forEach((k,v) -> parent.replayMismatchReasons.merge(k,v,Integer::sum));
        child.replayMismatchDetails.forEach((k,v) -> parent.replayMismatchDetails.merge(k,v,Integer::sum));
        child.legalityCopyCounts.forEach((k,v) -> parent.legalityCopyCounts.merge(k,v,Long::sum));
        child.legalityCopyNanos.forEach((k,v) -> parent.legalityCopyNanos.merge(k,v,Long::sum));
        child.phaseNanos.forEach((k,v) -> parent.phaseNanos.merge(k,v,Long::sum));
        child.phaseCounts.forEach((k,v) -> parent.phaseCounts.merge(k,v,Long::sum));
        for(var example:child.prefixMismatchExamples) if(parent.prefixMismatchExamples.size()<4) parent.prefixMismatchExamples.add(example);
        for(var example:child.replayMismatchExamples) SearchMismatchDiagnostics.addExample(parent.replayMismatchExamples,example);
        parent.forcedCompletionRescues[0]+=child.forcedCompletionRescues[0];
        parent.replayNanos[0]+=child.replayNanos[0];parent.snapshotCopyNanos[0]+=child.snapshotCopyNanos[0];
    }
    void collect(InformationSetMcts search,List<InformationSetMcts.Round> rounds) {
        for(var iterator=pending.entrySet().iterator();iterator.hasNext();) {
            var entry=iterator.next();if(!entry.getValue().isDone()) continue;
            var replay=result(entry.getValue());iterator.remove();completed++;
            search.root.mergeWorker(replay.root());merge(search.budget,replay.budget());
            if(replay.attempt()!=null) replay.attempt().finished=true;
            Object value=replay.value();var key=entry.getKey();
            for(var round:rounds) if(round.tasks.stream().anyMatch(t -> t.sample==key.sample() && t.path().equals(key.path()))) {
                round.workNanos+=replay.budget().replayNanos[0];break;
            }
            if(value==null) search.exhaustedPaths.add(key);
            else {
                search.cache.put(key,value);
                if(value instanceof ActionSearch.Fork fork && fork.reusable) search.sharedForks.put(key,fork);
                if(value instanceof SearchTree.Leaf leaf && leaf.depthIndependent) search.sharedLeaves.put(key,leaf);
            }
        }
        for(var iterator=beliefPending.entrySet().iterator();iterator.hasNext();) {
            var entry=iterator.next();var job=entry.getValue();if(!job.future().isDone()) continue;
            var replay=result(job.future());iterator.remove();
            search.asyncBeliefs.completed++;
            search.root.mergeWorker(replay.root());merge(job.owner().share,replay.budget());
            long elapsed=replay.budget().replayNanos[0];job.owner().attempt.replayNanos+=elapsed;
            search.measuredBeliefReplayNanos+=elapsed;search.measuredBeliefReplayNodes+=replay.budget().nodes;
            for(var round:rounds) if(round.tasks.stream().anyMatch(t -> t.opposing!=null
                    && t.opposing.information.equals(job.owner().fork.information))) {round.workNanos+=elapsed;break;}
            Object value=replay.value();
            if(value==null || value instanceof ActionSearch.RollbackCycle) job.owner().failures.put(entry.getKey(),value);
            else {
                search.planner.rememberReplay(entry.getKey(),value);job.owner().progressed=true;
                if(value instanceof ActionSearch.Fork) job.owner().branched=true;
            }
        }
    }
    void nextPass() {
        // Retain threads within one decision, never jobs, statistics or evidence.
        // Running cancelled jobs own detached state and their original profile;
        // late completions are unreachable from the next pass's pending maps.
        cancelJobs();
        submitted=completed=peakPending=0;
        profile=new SearchThreadProfile(profile.enabled);
        activity.reset();
    }
    private void cancelJobs() {
        beliefPending.values().forEach(job -> job.future().cancel(false));
        pending.values().forEach(f -> f.cancel(false));
        beliefPending.clear();pending.clear();
        for(var executor:List.of(simulations,inference))
            if(executor instanceof ThreadPoolExecutor pool) pool.purge();
    }
    public void close() {
        cancelJobs();
        // Do not interrupt running jobs, even those whose futures were cancelled.
        simulations.shutdown();inference.shutdown();
        // Every job owns its mutable state. Late completions cannot publish into a finished search.
    }
}
