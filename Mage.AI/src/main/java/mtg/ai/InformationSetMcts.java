package mtg.ai;

import java.util.*;
import mage.game.Game;

/** PUCT over actor information sets, paired worlds and deferred leaf waves.
 * Private opposing replies retain actor-belief minimax planning. Only complete
 * paired rounds enter root statistics; incomplete simulations never become zero.
 */
final class InformationSetMcts {
    static final double EXPLORATION=1.5;
    static final int ROOT_WARMUP_ROUNDS=1;
    static final double ROOT_VISIT_VALUE_TOLERANCE=.01;
    final ActionSearch.Root root;
    final UUID observer;
    final SearchKnowledge.Constraints knowledge;
    final ActionSearch.Budget budget;
    final int depth,samples,batchSize;
    final Map<String,Node> nodes=new HashMap<>();
    SearchContinuation.WarmStart warmStart;
    int inheritedTreeNodes;

    Node warmNode(Node node,String information) {
        if(warmStart==null) return node;
        var saved=warmStart.nodes().get(information);
        if(saved==null || !saved.actor().equals(node.actor) || !saved.menu().equals(node.edges.keySet())) return node;
        for(var item:saved.edges().entrySet()) {
            var edge=node.edges.get(item.getKey());var hint=item.getValue();
            if(hint.visits()<=0 || !Double.isFinite(hint.mean())) continue;
            edge.inheritedVisits=Math.min(hint.visits(),SearchContinuation.WARM_VISIT_LIMIT);
            edge.inheritedSum=edge.inheritedVisits*hint.mean();
        }
        inheritedTreeNodes++;
        return node;
    }
    ParallelSearch parallel;
    AsyncBeliefPlanner asyncBeliefs;
    static final Object PENDING=new Object();
    java.util.concurrent.Future<double[]> leafFuture;
    List<SearchTree.Leaf> inFlightLeaves=List.of();
    java.util.concurrent.Future<List<SearchPolicyBridge.Prediction>> policyFuture;
    List<ActionSearch.Fork> inFlightPolicies=List.of();
    long leafStarted,policyStarted;
    boolean inferenceFailed;
    // Offline observer only; never supplies priors, values or eligibility masks.
    interface SelectionObserver {void selected(Task task,ActionSearch.Fork fork,Node node,Edge edge,boolean discoverySelection);}
    SelectionObserver selectionObserver;
    final Map<ReplayKey,Object> cache=new HashMap<>();
    record ComparisonState(Map<String,String> sections,RollbackDiagnostics.Snapshot observation) {
        public Map<String,String> sections() {return observation==null?sections:observation.sections();}
    }
    record RollbackState(int sample,String observerState,Map<String,String> sections,RollbackDiagnostics.Snapshot observation) {
        public Map<String,String> sections() {return observation==null?sections:observation.sections();}
    }
    final Map<Integer,Map<String,ComparisonState>> passStates=new HashMap<>();
    // A query reached before any scripted branching is independent of the
    // depth cap. Never share horizon leaves, failures, Q values or visits.
    Map<ReplayKey,ActionSearch.Fork> sharedForks=new HashMap<>();
    Map<ReplayKey,SearchTree.Leaf> sharedLeaves=new HashMap<>();
    int crossDepthReplayHits,crossDepthLeafHits,replayWorkCacheHits;
    final Set<ReplayKey> resolvedReplayWork=new HashSet<>();
    final Set<ReplayKey> exhaustedPaths=new HashSet<>();
    final Map<String,Optional<ActionSearch.Answer>> opposingPlans=new HashMap<>();
    record DeferredPlan(ActionSearch.Fork fork,int sample,long started) {
        DeferredPlan(ActionSearch.Fork fork,int sample) {this(fork,sample,System.nanoTime());}
    }
    record PlanningCost(long nodes,long nanos,int observations) {}
    // Unknown, immediate-leaf and branching comparisons must not teach each
    // other misleading cost floors merely because their menus have equal width.
    record PlanningKey(int replies,int kind) {} // 0 unknown, 1 leaves, 2 branching
    final Map<PlanningKey,PlanningCost> planningCosts=new HashMap<>();
    final Map<PlanningKey,PlanningCost> incompletePlanningCosts=new HashMap<>();
    final Map<String,Integer> planningKinds=new HashMap<>();
    boolean planningBranched;
    long measuredBeliefInferenceNanos;int measuredBeliefInferenceBatches;
    long rootLeafBatchNanos;int rootLeafBatchCount;
    long measuredBeliefReplayNanos;
    int measuredBeliefReplayNodes;
    /** Reserve half the remaining work for consuming a wave's paired results.
     * Cached replays do not dilute the measured cost of fresh engine work.
     */
    int replyWaveWidth(ActionSearch.Budget share) {
        int width=Math.max(1,batchSize/2);
        width=Math.min(width,Math.max(1,(share.max-share.nodes)/4));
        if(measuredBeliefReplayNodes>=4) {
            long perNode=Math.max(1,measuredBeliefReplayNanos/measuredBeliefReplayNodes);
            long remaining=Math.max(0,share.deadline-System.nanoTime());
            width=(int)Math.min(width,Math.max(1,remaining/perNode/4));
        }
        return width;
    }
    BeliefBudgetDiagnostics.Attempt beliefAttempt;
    final Map<String,DeferredPlan> deferredPlans=new HashMap<>();
    record BeliefComparisonKey(String information,UUID actor,int sample,int depth,
                              List<ActionSearch.Answer> trace,List<ActionSearch.Answer> choices) {}
    static final class ReplyProgress {
        int index,prefetchedThrough;
        boolean initialPrefetched,leftDone;
        Double left;
        ActionSearch.Answer best;
        double bestMean=Double.POSITIVE_INFINITY;
    }
    static final class PlanningYield extends Error {
        PlanningYield() {super(null,null,false,false);}
    }
    final Map<BeliefComparisonKey,ReplyProgress> replyProgress=new HashMap<>();
    // These are private world/path keys, never actor information-set keys.
    record ValueWindow(SearchTree.CacheKey world,double alpha,double beta) {}
    record ValueBound(double value,int kind) { // -1 upper, 0 exact, +1 lower
        boolean usable(double alpha,double beta) {
            return kind==0 || kind<0 && value<=alpha || kind>0 && value>=beta;
        }
    }
    static final class ValueFrame {
        final ActionSearch.Fork fork;
        final List<ActionSearch.Answer> choices;
        final boolean maximize,openWindow;
        int index,prefetchedThrough;
        double alpha,beta,best;
        ActionSearch.Answer bestAction;
        ValueFrame(ActionSearch.Fork fork,List<ActionSearch.Answer> choices,boolean maximize,double alpha,double beta) {
            this.fork=fork;this.choices=List.copyOf(choices);this.maximize=maximize;
            this.alpha=alpha;this.beta=beta;
            openWindow=alpha==Double.NEGATIVE_INFINITY && beta==Double.POSITIVE_INFINITY;
            best=maximize?Double.NEGATIVE_INFINITY:Double.POSITIVE_INFINITY;
        }
    }
    final Map<ValueWindow,ValueFrame> valueFrames=new HashMap<>();
    final Map<SearchTree.CacheKey,ValueBound> beliefValues=new HashMap<>();
    int replyProgressVersion;
    final BeliefBudgetDiagnostics beliefBudget=new BeliefBudgetDiagnostics();
    final SearchTree planner;
    final SearchDeadlineProfile deadlineWork=new SearchDeadlineProfile();
    final List<Map<String,Object>> tacticalFallback=new ArrayList<>();
    int tacticalSamples,tacticalDepth;
    int[] rootProofs;
    boolean coveragePass;
    boolean deferPriors=true; // Package-local synchronous control for parity probes.
    int cacheHitsAtLastReplay,beliefLeafBatches,peakBeliefLeafBatch,redirectedCachedTraversal;
    int completedBeliefPlans,shallowBeliefPlans,incompleteBeliefDeepenings,minimumBeliefPlanDepth,maximumBeliefPlanDepth,beliefAlphaBetaCutoffs;
    boolean stoppedCachedTraversal,stoppedIncompleteRootCoverage;
    int rootWarmupWaits,cancelledPairedTasks,discoveryRounds,abortedDiscoveryRounds,deadlineAdmissionsSkipped;
    int completionPressureCycles,completionPriorityCycles;
    boolean completionAwareScheduling=!"0".equals(System.getenv("MTG_AI_SEARCH_COMPLETION_PRIORITY"));
    boolean guidedWidening=!"0".equals(System.getenv("MTG_AI_SEARCH_GUIDED_WIDENING"));
    long replayRoundNanos;int replayRoundCount,cachedSettlementRounds;
    int reusedPreferenceRounds,cachedPreferenceStreak,stalledDiscoveryAttempts,stalledDiscoveryCompleted;
    long beliefPlanningNanos,leafEvaluationNanos,priorEvaluationNanos,completedRoundNanos;
    int policyBatches,policyObservations,peakPolicyBatch;
    int cacheHits,abortedRounds,completedRounds,completedWarmupRounds,completedPreferenceRounds;
    int leafBatches,peakLeafBatch,maximumSelectedDepth,opponentPlans,skippedFailedPaths,peakPendingRootRounds;

    static final class Edge {
        final ActionSearch.Answer action;final double prior;
        int visits,pending,failures,discoveryVisits;double sum,discoverySum;boolean exhausted;
        double comparableSum;
        double[] worldSums, settledWorldSums;
        int[] settledWorldCounts;
        final Set<List<ReplayKey>> comparablePaths=new HashSet<>();
        ResolvedOutcome.Evidence resolvedEvidence;
        void recordComparableWorlds(Round round,int samples) {
            if(worldSums==null) {
                worldSums=new double[samples];settledWorldSums=new double[samples];settledWorldCounts=new int[samples];
            }
            for(var task:round.tasks) {
                worldSums[task.sample]+=task.value;
                if(task.fullySpecified || task.terminal) {
                    settledWorldSums[task.sample]+=task.value;settledWorldCounts[task.sample]++;
                }
            }
        }
        Map<List<ActionSearch.Recorded>,DoubleSummaryStatistics> castPlans,castPackages;
        final Map<String,Integer> castPlanDiagnostics=new TreeMap<>();
        void addCastPlan(List<ActionSearch.Recorded> plan,double value) {
            if(castPlans==null) castPlans=new LinkedHashMap<>();
            castPlans.computeIfAbsent(plan,k -> new DoubleSummaryStatistics()).accept(value);
        }
        void addCastPackage(List<ActionSearch.Recorded> plan,double value) {
            if(castPackages==null) castPackages=new LinkedHashMap<>();
            castPackages.computeIfAbsent(plan,k -> new DoubleSummaryStatistics()).accept(value);
        }
        List<ActionSearch.Recorded> bestCastPlan() {return bestRoute(castPlans);}
        List<ActionSearch.Recorded> bestCastPackage() {return bestRoute(castPackages);}
        private static List<ActionSearch.Recorded> bestRoute(Map<List<ActionSearch.Recorded>,DoubleSummaryStatistics> routes) {
            if(routes==null) return List.of();
            return routes.entrySet().stream().max(Comparator
                .comparingDouble((Map.Entry<List<ActionSearch.Recorded>,DoubleSummaryStatistics> e) -> e.getValue().getAverage())
                .thenComparingLong(e -> e.getValue().getCount())).orElseThrow().getKey();
        }
        // Selection guidance only. Never included in visits, novelty, Q reports,
        // paired coverage, proofs, or training evidence for this live decision.
        int inheritedVisits;double inheritedSum;
        long completedRoundNanos,replayRoundNanos,incompleteRoundNanos;int completedRoundCount,replayRoundCount;
        final Set<List<ReplayKey>> completedPaths=new HashSet<>(),discoveryPaths=new HashSet<>();
        int cachedReplayHits,minimumSelectedDepth,maximumSelectedDepth,fullySpecifiedLeafVisits,scriptedLeafVisits,terminalVisits;
        boolean replayWorkExhausted;
        int committedVisits,uncommittedVisits,unobservedCommitmentVisits,rollbackBoundaryVisits,rollbackContinuationVisits;
        int uncommittedOtherVisits,uncommittedUnavailableVisits;
        final Map<String,Integer> unavailableReasons=new TreeMap<>();
        final RollbackDiagnostics.Accumulator rollbackBoundary=new RollbackDiagnostics.Accumulator(RollbackDiagnostics.DETAILED);
        final ContinuationTrace.Accumulator continuationTrace=new ContinuationTrace.Accumulator();
        final Map<RollbackState,Integer> rollbackStates=new HashMap<>();
        Edge(ActionSearch.Answer action,double prior) {this.action=action;this.prior=prior;}
        double mean() {return visits+discoveryVisits==0?0:(sum+discoverySum)/(visits+discoveryVisits);}
        double selectionMean() {
            int count=visits+discoveryVisits+inheritedVisits;
            return count==0?0:(sum+discoverySum+inheritedSum)/count;
        }
        int uniqueEvidenceRounds() {
            var paths=new HashSet<>(completedPaths);paths.addAll(discoveryPaths);return paths.size();
        }
    }
    static final class Node {
        final UUID actor;final LinkedHashMap<ActionSearch.Answer,Edge> edges=new LinkedHashMap<>();
        Node(UUID actor,List<ActionSearch.Answer> choices,Map<ActionSearch.Answer,Double> logits) {
            this.actor=actor;
            double maximum=choices.stream().mapToDouble(a -> logits.getOrDefault(a,0.)).max().orElse(0);
            double sum=choices.stream().mapToDouble(a -> Math.exp(Math.max(-20,logits.getOrDefault(a,0.)-maximum))).sum();
            for(var a:choices) edges.put(a,new Edge(a,.95*Math.exp(Math.max(-20,logits.getOrDefault(a,0.)-maximum))/sum+.05/choices.size()));
        }
        Edge select(UUID observer) {
            return select(observer,e -> !e.exhausted);
        }
        Edge selectRoot(UUID observer) {return selectRoot(observer,e -> !e.exhausted);}
        Edge selectRoot(UUID observer,java.util.function.Predicate<Edge> allowed) {
            return selectRoot(observer,1,allowed);
        }
        Edge selectRoot(UUID observer,int minimumVisits,java.util.function.Predicate<Edge> allowed) {
            // One paired round per root at a time. Duplicate reservations can
            // revisit identical sampled paths before PUCT sees their outcomes.
            java.util.function.Predicate<Edge> eligible=e -> !e.exhausted && e.pending==0 && allowed.test(e);
            // A failed paired round is not coverage. Complete balanced initial
            // rounds before PUCT may accumulate preference visits. The warmup
            // counts observations, not failures or pending reservations.
            // Least-visited, then least-failed prevents easy roots dominating.
            int minimum=edges.values().stream().filter(e -> !e.exhausted && allowed.test(e))
                .mapToInt(e -> e.visits).min().orElse(minimumVisits);
            if(minimum<minimumVisits) {
                // Pipeline the next warmup sweep into otherwise idle slots.
                // Never duplicate an in-flight root or start preference work
                // until every viable root has completed the required coverage.
                return edges.values().stream().filter(eligible).filter(e -> e.visits<minimumVisits)
                    .min(Comparator.comparingInt((Edge e) -> e.visits)
                        .thenComparingInt(e -> e.failures)
                        .thenComparing(Comparator.comparingDouble((Edge e) -> e.prior).reversed()))
                    .orElse(null);
            }
            return select(observer,eligible);
        }
        Edge selectGuided(UUID observer,java.util.function.Predicate<Edge> allowed) {
            // Keep paired root coverage and discovery exhaustive. At ordinary
            // continuation forks, widen on completed visits, not failed work.
            int visits=edges.values().stream().mapToInt(e -> e.visits+e.discoveryVisits).sum();
            int width=4+(int)Math.sqrt(visits/4.);
            if(edges.size()<=width) return select(observer,allowed);
            var ordered=edges.values().stream().filter(allowed)
                .sorted(Comparator.comparingDouble((Edge e) -> e.prior).reversed()).toList();
            var admitted=new HashSet<>(ordered.subList(0,Math.min(width,ordered.size())));
            for(var edge:ordered) if(edge.action.action().equals("sendPlayerBoolean") && Boolean.FALSE.equals(edge.action.value()))
                admitted.add(edge); // Keep pass/decline available when offered.
            return select(observer,admitted::contains);
        }
        Edge select(UUID observer,java.util.function.Predicate<Edge> allowed) {
            // Give each offered choice initial coverage, including low-prior
            // tactical replies. Reservations spread concurrent traversals.
            Edge fresh=edges.values().stream().filter(allowed).filter(e -> e.visits+e.pending+e.failures==0)
                .max(Comparator.comparingDouble(e -> e.prior)).orElse(null);
            if(fresh!=null) return fresh;
            // Failed paired rounds are retry bookkeeping, not observations or
            // virtual visits. Charging them here suppresses hard-to-complete
            // actions and can teach resource failures as strategic preferences.
            return selectPuct(observer,allowed);
        }
        Edge selectPuct(UUID observer,java.util.function.Predicate<Edge> allowed) {
            double total=edges.values().stream().mapToDouble(e -> e.visits+e.pending+e.inheritedVisits).sum();
            double sign=actor.equals(observer)?1:-1;
            return edges.values().stream().filter(allowed).max(Comparator.comparingDouble((Edge e) -> sign*e.selectionMean()
                -.2*e.pending/(1.+e.visits+e.pending)
                +EXPLORATION*e.prior*Math.sqrt(Math.max(1,total))/(1+e.visits+e.pending+e.inheritedVisits))).orElse(null);
        }
    }
    record ReplayKey(int sample,List<ActionSearch.Answer> path) {}
    static final class Task {
        final int sample;
        private ReplayKey replayKey;
        List<ActionSearch.Answer> frontier;
        boolean cachedOnly;
        Round round;
        final List<Edge> reservations=new ArrayList<>();
        boolean finished,discover,fullySpecified,terminal,rollbackBoundaryValuation,rollbackContinuation;Double value;SearchTree.Leaf leaf;ActionSearch.Fork opposing;
        ActionSearch.Fork policy;
        int selectedDepth=1,cachedReplayHits;
        ActionSearch.Commitment commitment;
        ResolvedOutcome resolvedOutcome;
        Map<String,Object> continuationTrace;
        List<ActionSearch.Recorded> castPlan=List.of();
        boolean castPackageComplete;
        String castPlanStatus;
        Task(int sample,ActionSearch.Answer root) {this.sample=sample;setPath(List.of(root));}
        List<ActionSearch.Answer> path() {return replayKey.path();}
        void setPath(List<ActionSearch.Answer> path) {replayKey=new ReplayKey(sample,List.copyOf(path));}
        void advance(List<ActionSearch.Answer> trace,ActionSearch.Answer answer) {
            var child=new ArrayList<>(trace);child.add(answer);setPath(child);
        }
    }
    static final class Round {
        final Edge edge;final List<Task> tasks=new ArrayList<>();
        final boolean discovery;
        boolean stalledDiscovery;
        Map<Node,Edge> packageChoices;
        Map<List<ActionSearch.Answer>,ActionSearch.PackageAttempt> castAttempts;
        ActionSearch.PackageAttempt castAttempt(Task task) {
            return castAttempts==null?null:castAttempts.get(task.path());
        }
        ActionSearch.CastCheckpoint checkpoint(Task task,ActionSearch.PackageAttempt exact) {
            if(exact!=null && exact.checkpoint!=null) return exact.checkpoint;
            if(castAttempts!=null) for(var attempt:castAttempts.values()) {
                var checkpoint=attempt.checkpoint;
                if(checkpoint!=null && prefix(checkpoint.trace,task.path())) return checkpoint;
            }
            return null;
        }
        final long started=System.nanoTime();
        long workNanos;int replayNodes;
        Round(Edge edge,int samples) {this(edge,samples,false);}
        Round(Edge edge,int samples,boolean discovery) {
            this.edge=edge;this.discovery=discovery;edge.pending+=samples;
            for(int sample=0;sample<samples;sample++) {
                var task=new Task(sample,edge.action);
                task.round=this;tasks.add(task);
            }
        }
    }
    InformationSetMcts(ActionSearch.Root root,UUID observer,SearchKnowledge.Constraints knowledge,
                       ActionSearch.Budget budget,int depth,int samples,int batchSize) {
        this.root=root;this.observer=observer;this.knowledge=knowledge;this.budget=budget;
        this.depth=depth;this.samples=samples;this.batchSize=batchSize;
        planner=new SearchTree(root,observer,knowledge,budget);
        boolean eligible=samples>1 && budget.stablePriority && CastWorldSharing.eligible(root,observer);
        castAudit=eligible?root.castAudit(observer):null;
        if(castAudit!=null && castAudit.blocker()!=null) {
            budget.phaseCounts.merge("castWorldBlocked:"+castAudit.blocker(),1L,Long::sum);
            if(castAudit.diagnostic()!=null) budget.phaseCounts.merge(castAudit.diagnostic(),1L,Long::sum);
        }
    }
    final CastWorldSharing.Audit castAudit;
    final Map<ActionSearch.Answer,Boolean> castSources=new HashMap<>();
    long stalledDeadline=Long.MAX_VALUE;
    long deadline() {return Math.min(budget.deadline,stalledDeadline);}
    boolean withinDeadline() {return System.nanoTime()<deadline();}
    boolean available() {return budget.nodes<budget.max && withinDeadline();}
    static double normalized(double score) {
        return SearchModel.POLICY.get()!=null?Math.max(-1.,Math.min(1.,score)):Math.tanh(score/20.);
    }

    Object replay(Task task) {
        if(!withinDeadline()) return null;
        var key=task.replayKey;
        if(exhaustedPaths.contains(key)) {skippedFailedPaths++;return null;}
        var cached=cache.get(key);
        if(cached!=null) {
            // Node limits bound engine replays, not repeated visits through an
            // already expanded tree. Cached traversal has its own termination
            // guards below; charging it again starves paired root coverage.
            cacheHits++;task.cachedReplayHits++;return cached;
        }
        var shared=sharedForks.get(key);
        if(shared!=null) {
            crossDepthReplayHits++;cache.put(key,shared);return shared;
        }
        var leaf=sharedLeaves.get(key);
        if(leaf!=null) {
            crossDepthLeafHits++;cache.put(key,leaf);return leaf;
        }
        if(task.cachedOnly) return null;
        if(parallel!=null && parallel.pending.containsKey(key)) return PENDING;
        var round=task.round;
        var existing=round==null?null:round.castAttempt(task);
        var checkpoint=round==null?null:round.checkpoint(task,existing);
        if(existing!=null && checkpoint==null && !existing.released) {
            if(!existing.finished) return PENDING; // Wait in the coordinator, not in the worker pool.
            if(existing.fork!=null) {
                var fork=existing.fork;
                cache.put(key,fork);
                if(fork.reusable) sharedForks.put(key,fork);
                budget.phaseCounts.merge("castWorldSharedForks",1L,Long::sum);
                return fork;
            }
        }
        if(!available()) {
            // The replay cap does not invalidate already evaluated paths. Only
            // a cache miss is blocked; no missing world may become a visit.
            budget.failures.merge("node_limit",1,Integer::sum);
            exhaustedPaths.add(key);return null;
        }
        ActionSearch.PackageAttempt leader=null;
        if(existing==null && checkpoint==null && round!=null && castAudit!=null
                && castSources.computeIfAbsent(round.edge.action,a -> castAudit.allows(a) && CastWorldSharing.source(root.snapshot,observer,a)))
            leader=new ActionSearch.PackageAttempt(true);
        if(parallel!=null) {
            if(parallel.submit(key,root,observer,depth,budget,knowledge,deadline(),leader,checkpoint)) {
                rememberCastAttempt(round,key,leader);cacheHitsAtLastReplay=cacheHits;
            }
            return PENDING;
        }
        rememberCastAttempt(round,key,leader);
        boolean previous=ActionSearch.DEFER_LEAVES.get();
        try {
            ActionSearch.DEFER_LEAVES.set(true);
            cacheHitsAtLastReplay=cacheHits;
            Object result=ActionSearch.replay(root,observer,task.path(),depth,budget,
                1729L+104729L*task.sample,knowledge,null,leader,checkpoint);
            if(result!=null) {
                cache.put(key,result);
                if(result instanceof ActionSearch.Fork fork && fork.reusable) sharedForks.put(key,fork);
                if(result instanceof SearchTree.Leaf resolved && resolved.depthIndependent) sharedLeaves.put(key,resolved);
            } else exhaustedPaths.add(key);
            return result;
        } catch(ActionSearch.RollbackCycle cycle) {
            // This exact path returns to the original decision, so it cannot
            // supply a leaf value or a completed preference visit. Other
            // continuations of the root action remain available.
            exhaustedPaths.add(key);return null;
        } finally {
            if(leader!=null) leader.finished=true;
            ActionSearch.DEFER_LEAVES.set(previous);
        }
    }
    private static void rememberCastAttempt(Round round,ReplayKey key,ActionSearch.PackageAttempt attempt) {
        if(attempt==null) return;
        if(round.castAttempts==null) round.castAttempts=new HashMap<>();
        round.castAttempts.put(key.path(),attempt);
    }
    boolean hasReplayWork(int sample,List<ActionSearch.Answer> path) {
        return hasReplayWork(new ReplayKey(sample,List.copyOf(path)));
    }
    boolean hasReplayWork(ReplayKey key) {
        if(exhaustedPaths.contains(key)) return false;
        if(resolvedReplayWork.contains(key)) {replayWorkCacheHits++;return false;}
        boolean work=findReplayWork(key.sample(),key.path(),key);
        // Replay outcomes, leaf values and failed paths only become more
        // resolved within this depth pass. Negative answers are monotone;
        // never memoize a positive answer while siblings are still pending.
        if(!work) resolvedReplayWork.add(key);
        return work;
    }
    boolean findReplayWork(int sample,List<ActionSearch.Answer> path,ReplayKey key) {
        Object outcome=cache.get(key);
        if(outcome==null) return true;
        if(outcome instanceof Double) return false;
        if(outcome instanceof SearchTree.Leaf leaf) return leaf.value==null;
        var fork=(ActionSearch.Fork)outcome;
        List<ActionSearch.Answer> choices=fork.choices;
        if(fork.hiddenResponse) {
            var plan=opposingPlans.get(fork.information);
            if(plan==null) return true;
            if(plan.isEmpty()) return false;
            choices=List.of(plan.get());
        }
        for(var answer:choices) {
            var child=new ArrayList<>(fork.trace);child.add(answer);
            if(hasReplayWork(sample,child)) return true;
        }
        return false;
    }
    ActionSearch.Budget planningShare(int pending,boolean retried,int replies) {
        return planningShare(pending,retried,new PlanningKey(replies,0),1.);
    }
    ActionSearch.Budget planningShare(int pending,boolean retried,PlanningKey key,double unfinished) {
        int remaining=Math.max(0,budget.max-budget.nodes);
        long nanos=Math.max(0,deadline()-System.nanoTime());
        int divisor=retried?2:Math.max(2,pending);
        int nodes=Math.max(8,(int)Math.ceil(remaining/(double)divisor*unfinished));
        long allowance=(long)(nanos/divisor*unfinished);
        var cost=planningCosts.get(key);
        if(cost==null && key.kind()==0) {
            // Before replay reveals the continuation, bootstrap from the
            // cheapest observed class, not a mixture dominated by branching
            // plans. Once classified, recovery uses only its own class.
            cost=planningCosts.entrySet().stream().filter(entry -> entry.getKey().replies()==key.replies())
                .map(Map.Entry::getValue).min(Comparator.comparingLong(value -> value.nanos()/value.observations())).orElse(null);
        }
        if(cost!=null) {
            // Completed shallow comparisons supply a bounded remaining-work
            // floor, never evidence or permission to monopolize the parent.
            nodes=(int)Math.max(nodes,Math.min(Math.max(8,remaining/2),
                Math.ceil(cost.nodes()/(double)cost.observations()*unfinished)));
            allowance=Math.max(allowance,Math.min(nanos/2,(long)(cost.nanos()/cost.observations()*unfinished)));
        }
        var incomplete=incompletePlanningCosts.get(key);
        if(incomplete!=null) {
            // Censored attempts are lower bounds, not cheap successes. Grow a
            // bounded allowance so difficult widths are not permanently starved.
            nodes=(int)Math.max(nodes,Math.min(remaining/2,Math.ceil(incomplete.nodes()*unfinished)));
            allowance=Math.max(allowance,Math.min(nanos/2,(long)(incomplete.nanos()*unfinished)));
        }
        long reserve=rootLeafBatchCount==0?0:Math.min(nanos/4,rootLeafBatchNanos/rootLeafBatchCount);
        allowance=Math.min(allowance,Math.max(0,nanos-reserve)/2);
        return budget.share(Math.min(remaining,nodes),Math.max(1,(int)(allowance/1000000L)));
    }
    void recordIncompletePlanningCost(int replies,int nodes,long elapsed) {
        recordIncompletePlanningCost(new PlanningKey(replies,0),nodes,elapsed);
    }
    void recordIncompletePlanningCost(PlanningKey key,int nodes,long elapsed) {
        var measured=new PlanningCost(nodes+1,elapsed+elapsed/4,1);
        incompletePlanningCosts.merge(key,measured,(a,b) -> new PlanningCost(
            Math.max(a.nodes(),b.nodes()),Math.max(a.nanos(),b.nanos()),a.observations()+1));
        beliefBudget.increment("censoredPlanningCostSamples");
    }
    ActionSearch.Answer opposingPlan(ActionSearch.Fork fork,int sample) {
        return opposingPlan(fork,sample,2);
    }
    ActionSearch.Answer opposingPlan(ActionSearch.Fork fork,int sample,int pendingWarmupTasks) {
        return opposingPlan(fork,sample,pendingWarmupTasks,depth);
    }
    ActionSearch.Answer opposingPlan(ActionSearch.Fork fork,int sample,int pendingWarmupTasks,int planDepth) {
        return opposingPlan(fork,sample,pendingWarmupTasks,planDepth,false);
    }
    ActionSearch.Answer opposingPlan(ActionSearch.Fork fork,int sample,int pendingWarmupTasks,int planDepth,boolean cooperative) {
        if(asyncBeliefs!=null) return asyncBeliefs.plan(fork,sample,pendingWarmupTasks,planDepth);
        var cached=opposingPlans.get(fork.information);
        if(cached!=null) {
            beliefBudget.increment(cached.isPresent()?"cachedCompletedPlanReuses":"cachedIncompletePlanReuses");
            return cached.orElse(null);
        }
        if(!withinDeadline() || !available() && !deferredPlans.containsKey(fork.information)) {
            beliefBudget.increment("blockedByParentBudget");
            budget.failures.merge(withinDeadline()?"node_limit":"time_limit",1,Integer::sum);
            deferredPlans.remove(fork.information);
            beliefBudget.closeDeferred(fork.information,"deferredParentExhaustedPlans");
            String blockedInformation=fork.information;
            replyProgress.keySet().removeIf(key -> key.information().equals(blockedInformation));
            opposingPlans.put(fork.information,Optional.empty());return null;
        }
        var deferred=deferredPlans.remove(fork.information);
        boolean retried=deferred!=null;
        if(retried) {
            // Preserve the original world/trace so recovery reuses only its
            // actor-belief cache, even if another task shares the information set.
            fork=deferred.fork();sample=deferred.sample();
            beliefBudget.retry(fork.information);
        } else opponentPlans++;
        ActionSearch.Answer best=null;int completed=0;
        // Recovery retains cached actor-belief work and budgets only unfinished
        // paired comparisons; partial plans never supply values or root visits.
        int kind=planningKinds.getOrDefault(fork.information,0);
        var progress=replyProgress.get(new BeliefComparisonKey(fork.information,fork.actor,sample,1,
            List.copyOf(fork.trace),List.copyOf(fork.choices)));
        double unfinished=progress==null?1.:
            Math.max(1,2*fork.choices.size()-2*progress.index-(progress.leftDone?1:0))/(2.*fork.choices.size());
        var share=planningShare(pendingWarmupTasks,retried,new PlanningKey(fork.choices.size(),kind),unfinished);
        beliefBudget.increment(kind==2?"branchingPlanShares":kind==1?"leafPlanShares":"unknownPlanShares");
        if(unfinished<1.) beliefBudget.increment("remainingWorkShares");
        planningBranched=kind==2;
        int cachedBefore=planner.cache.size(),progressBefore=replyProgressVersion;
        boolean yielded=false;
        long planningStarted=System.nanoTime();
        var attempt=new BeliefBudgetDiagnostics.Attempt(planningStarted,share.deadline,budget.deadline,
            retried?planningStarted-deferred.started():0,fork.choices.size(),retried);
        beliefAttempt=attempt;
        try {
            // Recovery earns the first complete comparison, not speculative depth.
            for(int limit=1;limit<=(retried?1:planDepth);limit++) {
                ActionSearch.Answer next=null;
                try {next=beliefReply(fork,sample,share,limit,cooperative?Math.max(1,batchSize/2):Integer.MAX_VALUE);}
                catch(PlanningYield pause) {yielded=true;beliefBudget.increment("cooperativeYields");}
                catch(ActionSearch.Cut ex) {share.failures.merge(ex.reason,1,Integer::sum);}
                if(next==null) {
                    attempt.incompletePhase=yielded?"cooperative_yield":attempt.phase;
                    if(best!=null) incompleteBeliefDeepenings++;break;
                }
                if(limit==1 && !retried) {
                    var measured=new PlanningCost(share.nodes,System.nanoTime()-planningStarted,1);
                    planningCosts.merge(new PlanningKey(fork.choices.size(),planningBranched?2:1),measured,(a,b) -> new PlanningCost(
                        a.nodes()+b.nodes(),a.nanos()+b.nanos(),a.observations()+b.observations()));
                }
                best=next;completed=limit;
            }
        } finally {
            beliefPlanningNanos+=System.nanoTime()-planningStarted;
            budget.nodes+=share.nodes;
            share.failures.forEach((k,v) -> budget.failures.merge(k,v,Integer::sum));
            long now=System.nanoTime();
            beliefBudget.record(share.max,share.nodes,share.deadline-now,budget.deadline-now,
                budget.max-budget.nodes,completed,share.failures,yielded);
            beliefBudget.recordAttempt(attempt,now,completed);
            beliefAttempt=null;
        }
        // Further recovery must earn new reusable work and spend parent nodes,
        // bounding retries even with cached traversal. Structural mismatches
        // are not budget failures and must never be retried into evidence.
        int observedKind=planningBranched?2:completed>0?1:kind;
        planningKinds.put(fork.information,observedKind);
        boolean structuralFailure=share.failures.keySet().stream().anyMatch(key ->
            key.equals("path_mismatch") || key.equals("prefix_mismatch") || key.equals("unsupported_followup_menu"));
        if(best==null && !yielded && !structuralFailure && share.failures.keySet().stream()
                .anyMatch(key -> key.equals("time_limit") || key.equals("leaf_time_limit") || key.equals("node_limit")))
            recordIncompletePlanningCost(new PlanningKey(fork.choices.size(),observedKind),share.nodes,System.nanoTime()-planningStarted);
        boolean reusableProgress=share.nodes>0 && planner.cache.size()>cachedBefore || replyProgressVersion>progressBefore;
        if(best==null && !structuralFailure && (!retried || reusableProgress) && withinDeadline()
                && (available() || yielded) && (yielded || share.nodes>=share.max || System.nanoTime()>=share.deadline)) {
            // Yield to sibling worlds before spending the recovery allowance.
            // Pending is not a failed path, a cached empty plan or a value.
            deferredPlans.put(fork.information,new DeferredPlan(fork,sample));
            beliefBudget.defer(fork.information);
            if(retried) beliefBudget.increment("continuedIncompletePlans");
            return null;
        }
        if(best!=null) {
            if(retried) beliefBudget.increment("recoveredIncompletePlans");
            completedBeliefPlans++;
            if(completed<depth) shallowBeliefPlans++;
            minimumBeliefPlanDepth=minimumBeliefPlanDepth==0?completed:Math.min(minimumBeliefPlanDepth,completed);
            maximumBeliefPlanDepth=Math.max(maximumBeliefPlanDepth,completed);
        }
        String information=fork.information;
        replyProgress.keySet().removeIf(key -> key.information().equals(information));
        opposingPlans.put(fork.information,Optional.ofNullable(best));return best;
    }
    ActionSearch.Answer beliefReply(ActionSearch.Fork fork,int sample,ActionSearch.Budget share,int limit) {
        return beliefReply(fork,sample,share,limit,Integer.MAX_VALUE);
    }
    ActionSearch.Answer beliefReply(ActionSearch.Fork fork,int sample,ActionSearch.Budget share,int limit,int chunk) {
        var key=new BeliefComparisonKey(fork.information,fork.actor,sample,limit,List.copyOf(fork.trace),List.copyOf(fork.choices));
        var progress=replyProgress.computeIfAbsent(key,k -> new ReplyProgress());
        if(progress.index>0 || progress.leftDone) beliefBudget.increment("resumedReplyComparisons");
        if(!progress.initialPrefetched) {
            boolean complete=prefetchBeliefs(fork,sample,share,limit);
            progress.prefetchedThrough=complete?fork.choices.size():0;progress.initialPrefetched=true;
        }
        int completed=0;
        while(progress.index<fork.choices.size()) {
            if(completed>=chunk) throw new PlanningYield();
            int index=progress.index;
            if(index>=progress.prefetchedThrough)
                progress.prefetchedThrough=prefetchReplyLeaves(fork,sample,share,limit,index);
            if(beliefAttempt!=null) beliefAttempt.phase="paired_comparison";
            var answer=fork.choices.get(index);
            List<ActionSearch.Answer> path=new ArrayList<>(fork.trace);path.add(answer);
            var world=new SearchTree.World(sample,path);
            // Only an exact open-window first-belief result is retained. A
            // second-belief cutoff is a bound, never a cached exact value.
            if(!progress.leftDone) {
                try {progress.left=beliefValue(world,limit,share,new SearchTree.Belief(fork.actor,fork.trace.size(),0),
                    Double.NEGATIVE_INFINITY,Double.POSITIVE_INFINITY);} catch(ActionSearch.RollbackCycle cycle) {}
                progress.leftDone=true;replyProgressVersion++;
            } else beliefBudget.increment("retainedFirstBeliefValues");
            Double left=progress.left,right=null;
            double beta=progress.best==null || left==null?Double.POSITIVE_INFINITY:2*progress.bestMean-left;
            var second=new SearchTree.Belief(fork.actor,fork.trace.size(),1);
            try {right=beliefValue(world,limit,share,second,Double.NEGATIVE_INFINITY,beta);}
            catch(ActionSearch.RollbackCycle cycle) {}
            if(left!=null || right!=null) {
                if(left==null || right==null) throw new ActionSearch.Cut("mixed_rollback_belief");
                double mean=(left+right)/2;
                boolean cutoff=progress.best!=null && right>=beta && mean>=progress.bestMean;
                if(cutoff) beliefBudget.increment("pairedReplyCutoffs");
                else {
                    if(progress.best!=null && right>=beta) {
                        // Rounding must never promote a fail-high bound.
                        try {right=beliefValue(world,limit,share,second,Double.NEGATIVE_INFINITY,Double.POSITIVE_INFINITY);}
                        catch(ActionSearch.RollbackCycle cycle) {throw new ActionSearch.Cut("mixed_rollback_belief");}
                        mean=(left+right)/2;
                    }
                    if(progress.best==null || mean<progress.bestMean) {progress.best=answer;progress.bestMean=mean;}
                }
            }
            progress.index++;progress.leftDone=false;progress.left=null;replyProgressVersion++;completed++;
        }
        replyProgress.remove(key);return progress.best;
    }
    Object beliefReplay(SearchTree.World world,int limit,ActionSearch.Budget share,SearchTree.Belief belief) {
        if(asyncBeliefs!=null) return asyncBeliefs.replay(world,limit,belief);
        long started=System.nanoTime();int before=share.nodes;
        if(beliefAttempt!=null) beliefAttempt.lastOperation="replay";
        try {
            Object outcome=planner.replay(world,limit,share,belief);
            if(outcome instanceof ActionSearch.Fork) planningBranched=true;
            return outcome;
        }
        finally {
            long elapsed=System.nanoTime()-started;
            if(beliefAttempt!=null) beliefAttempt.replayNanos+=elapsed;
            if(share.nodes>before) {measuredBeliefReplayNanos+=elapsed;measuredBeliefReplayNodes+=share.nodes-before;}
        }
    }
    double beliefValue(SearchTree.World world,int limit,ActionSearch.Budget share,SearchTree.Belief belief,
                       double alpha,double beta) {
        if(System.nanoTime()>=share.deadline) throw new ActionSearch.Cut("time_limit");
        var key=new SearchTree.CacheKey(limit,world.sample(),List.copyOf(world.path()),belief);
        var cached=beliefValues.get(key);
        if(cached!=null && cached.usable(alpha,beta)) {
            beliefBudget.increment(cached.kind()==0?"exactSubtreeReuses":"boundedSubtreeReuses");
            return cached.value();
        }
        var window=new ValueWindow(key,alpha,beta);
        var frame=valueFrames.get(window);
        if(frame==null) {
            Object outcome=beliefReplay(world,limit,share,belief);
            if(outcome==null) throw new ActionSearch.Cut("incomplete_belief_search");
            if(outcome instanceof Double score) return score;
            if(outcome instanceof SearchTree.Leaf leaf) {
                if(leaf.value==null) evaluateBeliefLeaves(List.of(leaf),share);
                return leaf.base+leaf.value;
            }
            var fork=(ActionSearch.Fork)outcome;
            var choices=new ArrayList<>(fork.choices);
            var preferred=root.ordering.get(fork.information);
            if(preferred!=null && choices.remove(preferred)) choices.add(0,preferred);
            frame=new ValueFrame(fork,choices,fork.actor.equals(observer),alpha,beta);
            valueFrames.put(window,frame);
        } else beliefBudget.increment("resumedSubtreeComparisons");
        // A cut preserves the exact child/window continuation. Completed
        // children are not traversed again, even when the enclosing reply has
        // not yet earned a value. No frame is itself minimax evidence.
        while(frame.index<frame.choices.size()) {
            if(System.nanoTime()>=share.deadline) throw new ActionSearch.Cut("time_limit");
            int i=frame.index;
            if(frame.openWindow && i>=frame.prefetchedThrough)
                frame.prefetchedThrough=prefetchValueLeaves(world,limit,share,belief,frame.fork,frame.choices,i);
            var answer=frame.choices.get(i);var path=new ArrayList<>(frame.fork.trace);path.add(answer);
            double value;
            try {value=beliefValue(new SearchTree.World(world.sample(),path),limit,share,belief,frame.alpha,frame.beta);}
            catch(ActionSearch.RollbackCycle cycle) {frame.index++;replyProgressVersion++;continue;}
            if(frame.bestAction==null || (frame.maximize?value>frame.best:value<frame.best)) {
                frame.best=value;frame.bestAction=answer;
            }
            if(frame.maximize) frame.alpha=Math.max(frame.alpha,frame.best);else frame.beta=Math.min(frame.beta,frame.best);
            frame.index++;replyProgressVersion++;
            if(frame.alpha>=frame.beta) {if(frame.index<frame.choices.size()) beliefAlphaBetaCutoffs++;break;}
        }
        valueFrames.remove(window);
        beliefBudget.increment("completedSubtreeComparisons");
        if(frame.bestAction==null) throw new ActionSearch.RollbackCycle();
        root.ordering.put(frame.fork.information,frame.bestAction);
        int kind=frame.best<=alpha?-1:frame.best>=beta?1:0;
        var bound=new ValueBound(frame.best,kind);
        // A fail-high/low result must never overwrite an exact value or be
        // returned as exact when a retry opens the window.
        beliefValues.merge(key,bound,(old,next) -> old.kind()==0?old:next);
        if(kind==0) valueFrames.keySet().removeIf(pending -> pending.world().equals(key));
        return frame.best;
    }
    boolean prefetchFits(ActionSearch.Budget share,int replays,int batches) {
        long replay=measuredBeliefReplayNodes<4?0:measuredBeliefReplayNanos/measuredBeliefReplayNodes;
        long inference=measuredBeliefInferenceBatches==0?0:
            measuredBeliefInferenceNanos/measuredBeliefInferenceBatches;
        long remaining=Math.max(0,share.deadline-System.nanoTime());
        // Leave half the local time to consume the speculative wave. Unknown
        // costs retain bootstrap batching; a skip falls back to exact demand.
        boolean fits=replays*replay+batches*inference<=remaining/2;
        if(!fits) beliefBudget.increment("deadlinePrefetchSkips");
        return fits;
    }
    int prefetchValueLeaves(SearchTree.World world,int limit,ActionSearch.Budget share,SearchTree.Belief belief,
                            ActionSearch.Fork fork,List<ActionSearch.Answer> choices,int start) {
        int end=Math.min(choices.size(),start+Math.min(batchSize,2*replyWaveWidth(share)));
        if(!prefetchFits(share,end-start,1)) return start+1;
        if(asyncBeliefs!=null) {
            var requests=new ArrayList<AsyncBeliefPlanner.Request>();
            for(int index=start;index<end;index++) {
                var path=new ArrayList<>(fork.trace);path.add(choices.get(index));
                requests.add(new AsyncBeliefPlanner.Request(new SearchTree.World(world.sample(),path),limit,belief));
            }
            asyncBeliefs.prefetch(requests);
        }
        var leaves=new LinkedHashSet<SearchTree.Leaf>();
        for(int index=start;index<end;index++) {
            var path=new ArrayList<>(fork.trace);path.add(choices.get(index));
            Object child;
            try {child=beliefReplay(new SearchTree.World(world.sample(),path),limit,share,belief);}
            catch(ActionSearch.RollbackCycle cycle) {continue;}
            if(child==null) throw new ActionSearch.Cut("incomplete_belief_search");
            if(child instanceof ActionSearch.Fork) {
                evaluateBeliefLeaves(new ArrayList<>(leaves),share);return index+1;
            }
            if(child instanceof SearchTree.Leaf leaf && leaf.value==null) leaves.add(leaf);
        }
        evaluateBeliefLeaves(new ArrayList<>(leaves),share);return end;
    }
    int prefetchReplyLeaves(ActionSearch.Fork fork,int sample,ActionSearch.Budget share,int limit,int start) {
        // Admit at most one batch-sized group of immediate paired replies.
        // Stop at the first branching outcome: discovering leaves must not
        // expand speculative descendants or prepay the rest of a wide menu.
        beliefBudget.increment("boundedInitialReplyChunks");
        if(beliefAttempt!=null) beliefAttempt.phase="prefetch_initial";
        int end=Math.min(fork.choices.size(),start+replyWaveWidth(share));
        if(!prefetchFits(share,2*(end-start),1)) return start+1;
        if(asyncBeliefs!=null) prefetchAsyncReplies(fork,sample,limit,start,end);
        var leaves=new LinkedHashSet<SearchTree.Leaf>();
        for(int index=start;index<end;index++) for(int belief=0;belief<2;belief++) {
            if(System.nanoTime()>=share.deadline) throw new ActionSearch.Cut("time_limit");
            var path=new ArrayList<>(fork.trace);path.add(fork.choices.get(index));
            Object outcome;
            try {outcome=beliefReplay(new SearchTree.World(sample,path),limit,share,
                new SearchTree.Belief(fork.actor,fork.trace.size(),belief));}
            catch(ActionSearch.RollbackCycle cycle) {continue;}
            if(outcome==null) throw new ActionSearch.Cut("incomplete_belief_prefetch");
            if(outcome instanceof ActionSearch.Fork) {
                beliefBudget.increment("stoppedReplyPrefetchAtFork");
                evaluateBeliefLeaves(new ArrayList<>(leaves),share);return index+1;
            }
            if(outcome instanceof SearchTree.Leaf leaf && leaf.value==null) leaves.add(leaf);
            if(leaves.size()>=batchSize) {evaluateBeliefLeaves(new ArrayList<>(leaves),share);leaves.clear();}
        }
        evaluateBeliefLeaves(new ArrayList<>(leaves),share);return end;
    }
    boolean prefetchBeliefs(ActionSearch.Fork fork,int sample,ActionSearch.Budget share,int limit) {
        // Small menus may prefetch one whole frontier. Wide menus use bounded
        // immediate-leaf chunks interleaved with paired comparisons instead
        // of prepaying every reply/belief. Selection still requires all
        // replies and both beliefs (or a sound paired lower bound).
        if(fork.choices.size()>replyWaveWidth(share)
                || !prefetchFits(share,2*fork.choices.size(),1)) {
            beliefBudget.increment("demandInitialReplyFrontiers");return false;
        }
        beliefBudget.increment("batchedInitialReplyFrontiers");
        record Frontier(int sample,SearchTree.Belief belief,ActionSearch.Fork fork) {}
        var frontiers=new ArrayList<Frontier>();
        var leaves=new LinkedHashSet<SearchTree.Leaf>();
        long frontierSize=0,frontierReplays=0;
        if(beliefAttempt!=null) beliefAttempt.phase="prefetch_initial";
        // Inspect immediate outcomes first. Their observed menus bound the
        // next frontier without replaying descendants just to size it.
        if(asyncBeliefs!=null) prefetchAsyncReplies(fork,sample,limit,0,fork.choices.size());
        for(var answer:fork.choices) for(int belief=0;belief<2;belief++) {
            if(System.nanoTime()>=share.deadline) throw new ActionSearch.Cut("time_limit");
            var path=new ArrayList<>(fork.trace);path.add(answer);
            Object outcome;
            try {outcome=beliefReplay(new SearchTree.World(sample,path),limit,share,
                new SearchTree.Belief(fork.actor,fork.trace.size(),belief));}
            catch(ActionSearch.RollbackCycle cycle) {continue;}
            if(outcome==null) throw new ActionSearch.Cut("incomplete_belief_prefetch");
            if(outcome instanceof SearchTree.Leaf leaf && leaf.value==null && leaves.add(leaf)) frontierSize++;
            else if(outcome instanceof ActionSearch.Fork child) {
                frontiers.add(new Frontier(sample,new SearchTree.Belief(fork.actor,fork.trace.size(),belief),child));
                frontierSize+=child.choices.size();frontierReplays+=child.choices.size();
            }
            if(leaves.size()>=batchSize) {evaluateBeliefLeaves(new ArrayList<>(leaves),share);leaves.clear();}
        }
        if(!frontiers.isEmpty()) {
            boolean fits=frontierSize<=Math.min(batchSize,2L*replyWaveWidth(share))
                && frontierReplays<=Math.max(0,share.max-share.nodes)
                && prefetchFits(share,(int)frontierReplays,1);
            beliefBudget.increment(fits?"batchedReplyFrontiers":"demandReplyFrontiers");
            // Preserve batching for a whole small frontier. Wide frontiers stay
            // demand-driven so paired alpha-beta can avoid speculative work.
            if(fits && beliefAttempt!=null) beliefAttempt.phase="prefetch_frontier";
            if(fits && asyncBeliefs!=null) {
                var requests=new ArrayList<AsyncBeliefPlanner.Request>();
                for(var frontier:frontiers) for(var answer:frontier.fork().choices) {
                    var path=new ArrayList<>(frontier.fork().trace);path.add(answer);
                    requests.add(new AsyncBeliefPlanner.Request(new SearchTree.World(frontier.sample(),path),limit,frontier.belief()));
                }
                asyncBeliefs.prefetch(requests);
            }
            if(fits) for(var frontier:frontiers) for(var answer:frontier.fork().choices) {
                if(System.nanoTime()>=share.deadline) throw new ActionSearch.Cut("time_limit");
                var path=new ArrayList<>(frontier.fork().trace);path.add(answer);
                Object outcome;
                try {outcome=beliefReplay(new SearchTree.World(frontier.sample(),path),limit,share,frontier.belief());}
                catch(ActionSearch.RollbackCycle cycle) {continue;}
                if(outcome==null) throw new ActionSearch.Cut("incomplete_belief_prefetch");
                if(outcome instanceof SearchTree.Leaf leaf && leaf.value==null) leaves.add(leaf);
                if(leaves.size()>=batchSize) {evaluateBeliefLeaves(new ArrayList<>(leaves),share);leaves.clear();}
            }
        }
        evaluateBeliefLeaves(new ArrayList<>(leaves),share);
        return true;
    }
    void prefetchAsyncReplies(ActionSearch.Fork fork,int sample,int limit,int start,int end) {
        var requests=new ArrayList<AsyncBeliefPlanner.Request>();
        for(int index=start;index<end;index++) for(int belief=0;belief<2;belief++) {
            var path=new ArrayList<>(fork.trace);path.add(fork.choices.get(index));
            requests.add(new AsyncBeliefPlanner.Request(new SearchTree.World(sample,path),limit,
                new SearchTree.Belief(fork.actor,fork.trace.size(),belief)));
        }
        asyncBeliefs.prefetch(requests);
    }
    void evaluateBeliefLeaves(List<SearchTree.Leaf> leaves,ActionSearch.Budget share) {
        if(leaves.isEmpty()) return;
        if(asyncBeliefs!=null) {asyncBeliefs.evaluate(leaves);return;}
        double[] values;
        long started=System.nanoTime();
        if(beliefAttempt!=null) beliefAttempt.lastOperation="leaf_inference";
        try {values=SearchModel.evaluateLeaves(leaves,share.deadline);}
        finally {
            long elapsed=System.nanoTime()-started;
            leafEvaluationNanos+=elapsed;
            if(beliefAttempt!=null) beliefAttempt.inferenceNanos+=elapsed;
            measuredBeliefInferenceNanos+=elapsed;measuredBeliefInferenceBatches++;
        }
        if(System.nanoTime()>=share.deadline) throw new ActionSearch.Cut("leaf_time_limit");
        beliefLeafBatches++;peakBeliefLeafBatch=Math.max(peakBeliefLeafBatch,leaves.size());
        for(int i=0;i<values.length;i++) leaves.get(i).value=values[i];
    }
    void advance(Task task) {
        Object outcome=replay(task);
        if(outcome==PENDING) return;
        if(outcome==null) {task.finished=true;return;}
        maximumSelectedDepth=Math.max(maximumSelectedDepth,task.selectedDepth);
        if(outcome instanceof Double score) {
            task.value=normalized(score);task.terminal=true;task.finished=true;
            if(budget.compareResolvedOutcomes) task.resolvedOutcome=ResolvedOutcome.terminal((int)Math.signum(score));
            return;
        }
        if(outcome instanceof SearchTree.Leaf leaf) {
            task.terminal=leaf.terminal;
            task.fullySpecified=!leaf.terminal && leaf.depthIndependent;task.resolvedOutcome=leaf.resolvedOutcome;
            task.rollbackBoundaryValuation=leaf.rollbackBoundaryValuation;
            task.rollbackContinuation=leaf.rollbackContinuation;
            task.commitment=leaf.commitment;
            task.continuationTrace=leaf.continuationTrace;
            task.castPlan=leaf.castPlan;task.castPackageComplete=leaf.castPackageComplete;task.castPlanStatus=leaf.castPlanStatus;
            if(leaf.value!=null) {task.value=normalized(leaf.base+leaf.value);task.finished=true;}
            else task.leaf=leaf;
            return;
        }
        var fork=(ActionSearch.Fork)outcome;
        if(fork.pendingPolicy!=null) {task.policy=fork;return;}
        ActionSearch.Answer answer;
        if(fork.hiddenResponse) {
            // The true-root outcome is never backed up into opposing private
            // reply statistics. Plan from that actor's two counterfactual hands.
            task.opposing=fork;return;
        } else {
            Node node=nodes.computeIfAbsent(fork.information,k -> warmNode(new Node(fork.actor,fork.choices,fork.priors),k));
            if(!node.actor.equals(fork.actor) || !node.edges.keySet().equals(new HashSet<>(fork.choices)))
                throw new IllegalStateException("MCTS information-set menu mismatch");
            var paired=fork.packagedChoice && fork.actor.equals(observer) && task.round!=null && samples>1?task.round:null;
            java.util.function.Predicate<Edge> viable=candidate -> {
                var path=new ArrayList<>(fork.trace);path.add(candidate.action);
                if(exhaustedPaths.contains(new ReplayKey(task.sample,path))) return false;
                if(paired==null) return true;
                // Retry another shared route if a world at the same fork
                // already rejected this exact path.
                return java.util.stream.IntStream.range(0,samples).noneMatch(sample ->
                    exhaustedPaths.contains(new ReplayKey(sample,path))
                    && cache.get(new ReplayKey(sample,fork.trace)) instanceof ActionSearch.Fork other
                    && other.information.equals(fork.information));
            };
            if(paired!=null && paired.packageChoices==null) paired.packageChoices=new IdentityHashMap<>();
            Edge shared=paired==null?null:paired.packageChoices.get(node);
            Edge edge=shared==null && task.discover?node.select(observer,candidate -> {
                var path=new ArrayList<>(fork.trace);path.add(candidate.action);
                return viable.test(candidate) && hasReplayWork(task.sample,path);
            }):null;
            boolean discoverySelection=edge!=null;
            if(shared!=null) edge=viable.test(shared)?shared:null;
            else if(task.frontier!=null && fork.trace.size()<task.frontier.size()) {
                var forced=task.frontier.get(fork.trace.size());
                edge=node.edges.get(forced);
                if(edge!=null && !viable.test(edge)) edge=null;
            } else if(edge==null) {
                var preferred=preferDistinctTapRoutes(node,fork.tapRouteGroups,viable);
                edge=fork.actor.equals(observer)?null:cachedOpponentReply(task,fork,node);
                if(edge==null && guidedWidening && !task.discover && node.edges.size()>4) {
                    budget.phaseCounts.merge("guidedContinuationSelections",1L,Long::sum);
                    edge=node.selectGuided(observer,preferred);
                } else if(edge==null) edge=node.select(observer,preferred);
            }
            if(edge==null) {
                // A forced frontier or a choice reserved by a sibling is not
                // proof that the parent fork has no legal alternatives.
                if(node.edges.values().stream().noneMatch(viable)) exhaustedPaths.add(task.replayKey);
                task.finished=true;return;
            }
            if(selectionObserver!=null) selectionObserver.selected(task,fork,node,edge,discoverySelection);
            if(paired!=null && shared==null) paired.packageChoices.put(node,edge);
            edge.pending++;task.reservations.add(edge);answer=edge.action;
        }
        advanceChoice(task,fork,answer);
    }
    private Edge cachedOpponentReply(Task task,ActionSearch.Fork fork,Node node) {
        // If every immediate reply has a valued leaf, exploring a cached
        // cooperative reply again adds no evidence. Use the worst observed
        // mean without reading this world's hidden cards to select the reply.
        var path=new ArrayList<>(fork.trace);path.add(null);
        Edge best=null;
        for(var edge:node.edges.values()) {
            if(edge.visits==0) return null;
            path.set(path.size()-1,edge.action);
            var key=new ReplayKey(task.sample,path);
            if(exhaustedPaths.contains(key)) return null;
            var outcome=cache.get(key);
            if(!(outcome instanceof Double) && !(outcome instanceof SearchTree.Leaf leaf && leaf.value!=null)) return null;
            if(best==null || edge.mean()<best.mean()) best=edge;
        }
        return best;
    }
    void plan(Task task,int pendingWarmupTasks,boolean covering) {
        var fork=task.opposing;
        // Root coverage needs one complete opposing comparison, not speculative
        // private deepening before sibling worlds have supplied their evidence.
        var answer=opposingPlan(fork,task.sample,pendingWarmupTasks,covering?1:depth,true);
        if(answer==null && (deferredPlans.containsKey(fork.information)
                || asyncBeliefs!=null && asyncBeliefs.pending(fork.information))) return;
        task.opposing=null;
        if(answer==null) {
            exhaustedPaths.add(task.replayKey);
            task.finished=true;return;
        }
        advanceChoice(task,fork,answer);
    }
    static java.util.function.Predicate<Edge> preferDistinctTapRoutes(Node node,
            Map<ActionSearch.Answer,ActionSearch.Answer> groups,java.util.function.Predicate<Edge> viable) {
        if(groups.isEmpty()) return viable;
        var tried=new HashSet<ActionSearch.Answer>();
        for(var edge:node.edges.values()) {
            var group=groups.get(edge.action);
            if(group!=null && edge.visits+edge.discoveryVisits+edge.inheritedVisits+edge.pending>0) tried.add(group);
        }
        if(tried.isEmpty()) return viable;
        for(var edge:node.edges.values()) {
            var group=groups.get(edge.action);
            if(group!=null && !tried.contains(group) && viable.test(edge))
                return candidate -> viable.test(candidate) && !tried.contains(groups.get(candidate.action));
        }
        return viable;
    }
    void advanceChoice(Task task,ActionSearch.Fork fork,ActionSearch.Answer answer) {
        if(!fork.packagedChoice) task.selectedDepth++;
        maximumSelectedDepth=Math.max(maximumSelectedDepth,task.selectedDepth);
        task.advance(fork.trace,answer);
    }
    void plan(Round round,Task task,int pendingWarmupTasks,boolean covering) {
        long started=System.nanoTime();int nodes=budget.nodes;
        try {plan(task,pendingWarmupTasks,covering);}
        finally {round.workNanos+=System.nanoTime()-started;round.replayNodes+=budget.nodes-nodes;}
    }
    int pendingWarmupTasks(List<Round> rounds) {
        return (int)rounds.stream().filter(r -> !failed(r) && !r.discovery
                && r.edge.visits<samples*ROOT_WARMUP_ROUNDS)
            .flatMap(r -> r.tasks.stream()).filter(t -> !t.finished && t.opposing!=null)
            .map(t -> t.opposing.information)
            .filter(key -> !opposingPlans.containsKey(key) && !deferredPlans.containsKey(key)
                && (asyncBeliefs==null || !asyncBeliefs.pending(key)))
            .distinct().count();
    }
    int roundProgress(Round round) {
        // Partial private minimax work is not a completed world. Treating it as
        // root progress would let one expensive retry starve untouched siblings.
        return (int)round.tasks.stream().filter(t -> t.value!=null).count();
    }
    List<Round> completionOrder(List<Round> rounds) {
        if(!completionAwareScheduling) return rounds;
        var ordered=new ArrayList<>(rounds);
        boolean covering=needsWarmup(rounds);
        // A second sweep must not starve a root's first mandatory comparison.
        // Preserve FIFO replay admission within an equal warmup tier; partial
        // world completion becomes a replay priority only after full coverage.
        if(covering) ordered.sort(Comparator.comparingInt(r -> coverageTier(r,true)));
        else ordered.sort(Comparator.comparingInt(this::roundProgress).reversed());
        return ordered;
    }
    boolean shouldFinishPairs(Node node,List<Round> rounds) {
        // Never trade mandatory root breadth for another completed sibling:
        // a retained comparison needs fresh balanced coverage of every root.
        if(!completionAwareScheduling || minimumRootRounds(node,samples)<ROOT_WARMUP_ROUNDS) return false;
        int unfinished=0;boolean partial=false;
        for(var round:rounds) if(!failed(round)) {
            int progress=roundProgress(round);
            int remaining=round.tasks.size()-progress;
            if(remaining>0) {unfinished+=remaining;partial|=progress>0;}
        }
        if(unfinished==0) return false;
        // No speculative private-plan progress is treated as earned evidence.
        // Reserve scarce slots for observed partial pairs, and time for any
        // in-flight pairs once complete-round costs have actually been measured.
        if(partial && budget.max-budget.nodes<=unfinished*2) return true;
        long estimate=rounds.stream().filter(r -> !failed(r))
            .mapToLong(r -> estimatedRoundNanos(r.edge)).max().orElse(0);
        return estimate>0 && deadline()-System.nanoTime()<=estimate;
    }
    boolean needsWarmup(List<Round> rounds) {
        return rounds.stream().anyMatch(r -> !failed(r) && r.edge.visits<ROOT_WARMUP_ROUNDS*samples);
    }
    int coverageTier(Round round,boolean covering) {
        return covering?Math.min(round.edge.visits,ROOT_WARMUP_ROUNDS*samples):0;
    }
    boolean waitForPendingNovelty(Edge edge,List<Round> rounds,boolean covering,boolean discovery) {
        if(covering || discovery || rounds.stream().noneMatch(r -> r.discovery && !failed(r)
                && r.tasks.stream().anyMatch(t -> t.value==null))) return false;
        // Do not add cached preference visits while an already funded distinct
        // pair waits for replay/inference. No missing world receives credit.
        return java.util.stream.IntStream.range(0,samples).noneMatch(s -> hasReplayWork(s,List.of(edge.action)));
    }
    // Reserve a distinct unresolved frontier before allowing a second pair
    // through a root. Prefix overlap also excludes work awaiting inference.
    static boolean prefix(List<ActionSearch.Answer> a,List<ActionSearch.Answer> b) {
        return a.size()<=b.size() && b.subList(0,a.size()).equals(a);
    }
    List<ActionSearch.Answer> freeFrontier(int sample,List<ActionSearch.Answer> path,List<Round> rounds) {
        var key=new ReplayKey(sample,List.copyOf(path));
        if(!hasReplayWork(key)) return null;
        var outcome=cache.get(key);
        if(outcome instanceof Double || outcome instanceof SearchTree.Leaf leaf && leaf.value!=null) return null;
        if(outcome instanceof ActionSearch.Fork fork && fork.pendingPolicy==null && !fork.hiddenResponse) {
            var available=new LinkedHashMap<ActionSearch.Answer,List<ActionSearch.Answer>>();
            for(var answer:fork.choices) {
                var child=new ArrayList<>(fork.trace);child.add(answer);
                var frontier=freeFrontier(sample,child,rounds);
                if(frontier!=null) available.put(answer,frontier);
            }
            var node=nodes.get(fork.information);
            if(node!=null) {
                var edge=node.select(observer,candidate -> available.containsKey(candidate.action));
                return edge==null?null:available.get(edge.action);
            }
            return available.values().stream().findFirst().orElse(null);
        }
        for(var round:rounds) for(var task:round.tasks) if(task.sample==sample) {
            var reserved=task.frontier==null?task.path():task.frontier;
            if(prefix(reserved,path) || prefix(path,reserved)) return null;
        }
        return List.copyOf(path);
    }
    List<List<ActionSearch.Answer>> freeFrontiers(Edge edge,List<Round> rounds) {
        var paths=new ArrayList<List<ActionSearch.Answer>>();
        for(int sample=0;sample<samples;sample++) {
            var path=freeFrontier(sample,List.of(edge.action),rounds);
            if(path==null) return null;
            paths.add(path);
        }
        return paths;
    }
    boolean coordinatorReady(List<Round> rounds) {
        if(leafFuture!=null && leafFuture.isDone() || policyFuture!=null && policyFuture.isDone()
                || parallel.pending.values().stream().anyMatch(java.util.concurrent.Future::isDone)
                || parallel.beliefPending.values().stream().anyMatch(job -> job.future().isDone())) return true;
        for(var round:rounds) for(var task:round.tasks) if(!task.finished) {
            if(task.opposing!=null && asyncBeliefs.ready(task.opposing.information)) return true;
            if(task.leaf!=null && task.leaf.value!=null) return true;
            if(task.policy==null && task.leaf==null && task.opposing==null) {
                var key=task.replayKey;
                if(cache.containsKey(key)) return true;
                var cast=round.castAttempt(task);
                if(cast!=null && !cast.released && round.checkpoint(task,cast)==null) {
                    if(!cast.finished) continue;
                    if(cast.fork!=null) return true;
                }
                if(!parallel.pending.containsKey(key) && parallel.hasCapacity()) return true;
            }
        }
        return false;
    }
    List<Round> planningOrder(List<Round> rounds,Round previous) {
        var ordered=new ArrayList<>(rounds);
        if(!ordered.isEmpty() && previous!=null) Collections.rotate(ordered,-(rounds.indexOf(previous)+1));
        // Stable sorting preserves rotation within equal coverage/progress.
        boolean covering=needsWarmup(rounds);
        ordered.sort(Comparator.comparingInt((Round r) -> coverageTier(r,covering))
            .thenComparing(Comparator.comparingInt(this::roundProgress).reversed()));return ordered;
    }
    Round planNext(List<Round> rounds,Round previous) {
        if(rounds.isEmpty()) return previous;
        var ordered=planningOrder(rounds,previous);
        // Preserve coverage tiers even when a more advanced sibling has a
        // completed world. Fresh plans precede retries within each tier.
        boolean covering=needsWarmup(rounds);
        var tiers=new TreeSet<Integer>();ordered.forEach(r -> tiers.add(coverageTier(r,covering)));
        for(int tier:tiers) {
            var priorities=new TreeSet<Integer>(Comparator.reverseOrder());
            ordered.stream().filter(r -> coverageTier(r,covering)==tier).forEach(r -> priorities.add(roundProgress(r)));
            for(int priority:priorities) for(boolean retry:List.of(false,true)) for(var round:ordered) {
                if(coverageTier(round,covering)!=tier || roundProgress(round)!=priority || failed(round)) continue;
                if(retry && round.tasks.stream().anyMatch(t -> !t.finished && t.opposing==null)) continue;
                var task=round.tasks.stream().filter(t -> !t.finished && t.opposing!=null
                    && deferredPlans.containsKey(t.opposing.information)==retry
                    && (asyncBeliefs==null || asyncBeliefs.ready(t.opposing.information))).findFirst();
                if(task.isPresent()) {
                    boolean coveringRound=round.edge.visits<samples*ROOT_WARMUP_ROUNDS && !round.discovery;
                    int pending=coveringRound?pendingWarmupTasks(rounds):2;
                    plan(round,task.get(),pending,coveringRound);return round;
                }
            }
        }
        return previous;
    }
    boolean flush(List<Task> tasks) {
        if(parallel!=null) return flushAsync(tasks);
        var leaves=tasks.stream().filter(t -> t.leaf!=null).map(t -> t.leaf).distinct().toList();
        try {
            for(int offset=0;offset<leaves.size();offset+=batchSize) {
                var batch=leaves.subList(offset,Math.min(leaves.size(),offset+batchSize));
                double[] values;
                long started=System.nanoTime();
                try {values=SearchModel.evaluateLeaves(batch,deadline());}
                finally {
                    long elapsed=System.nanoTime()-started;
                    leafEvaluationNanos+=elapsed;beliefBudget.sharedRootLeafNanos+=elapsed;
                    rootLeafBatchNanos+=elapsed;rootLeafBatchCount++;
                }
                leafBatches++;peakLeafBatch=Math.max(peakLeafBatch,batch.size());
                for(int i=0;i<values.length;i++) batch.get(i).value=values[i];
            }
            for(Task task:tasks) if(task.leaf!=null) {
                task.value=normalized(task.leaf.base+task.leaf.value);task.finished=true;task.leaf=null;
            }
            return true;
        } catch(ActionSearch.Cut ex) {budget.failures.merge(ex.reason,1,Integer::sum);return false;}
    }
    boolean flushAsync(List<Task> tasks) {
        try {
            if(leafFuture!=null && leafFuture.isDone()) {
                var values=ParallelSearch.result(leafFuture);
                for(int i=0;i<values.length;i++) inFlightLeaves.get(i).value=values[i];
                long elapsed=System.nanoTime()-leafStarted;
                leafEvaluationNanos+=elapsed;beliefBudget.sharedRootLeafNanos+=elapsed;
                rootLeafBatchNanos+=elapsed;rootLeafBatchCount++;
                leafBatches++;peakLeafBatch=Math.max(peakLeafBatch,inFlightLeaves.size());
                asyncBeliefs.leafBatch(inFlightLeaves,elapsed);
                leafFuture=null;inFlightLeaves=List.of();
            }
            for(var task:tasks) if(task.leaf!=null && task.leaf.value!=null) {
                task.value=normalized(task.leaf.base+task.leaf.value);task.finished=true;task.leaf=null;
            }
            if(leafFuture==null) {
                asyncBeliefs.leaves.removeIf(leaf -> leaf.value!=null);
                var batch=java.util.stream.Stream.concat(tasks.stream().filter(t -> t.leaf!=null).map(t -> t.leaf),
                    asyncBeliefs.leaves.stream()).distinct().limit(batchSize).toList();
                if(!batch.isEmpty()) {
                    inFlightLeaves=batch;leafStarted=System.nanoTime();
                    long limit=deadline();
                    leafFuture=parallel.infer(() -> SearchModel.evaluateLeaves(batch,limit));
                }
            }
            return true;
        } catch(ActionSearch.Cut cut) {
            if(asyncBeliefs.failLeaves(inFlightLeaves,cut)) {leafFuture=null;inFlightLeaves=List.of();return true;}
            budget.failures.merge(cut.reason,1,Integer::sum);return false;
        }
    }
    void asyncPriors(List<Task> pending) {
        if(policyFuture!=null && policyFuture.isDone()) {
            List<SearchPolicyBridge.Prediction> predictions;
            try {predictions=ParallelSearch.result(policyFuture);}
            catch(ActionSearch.Cut cut) {
                if(!asyncBeliefs.failPolicies(inFlightPolicies,cut)) throw cut;
                policyFuture=null;inFlightPolicies=List.of();return;
            }
            for(int i=0;i<predictions.size();i++) {
                var fork=inFlightPolicies.get(i);var scores=new LinkedHashMap<ActionSearch.Answer,Double>();
                for(int j=0;j<fork.choices.size();j++) scores.put(fork.choices.get(j),predictions.get(i).priors()[j]);
                root.policyPriors.put(fork.information,Map.copyOf(scores));
            }
            int count=inFlightPolicies.size();policyObservations+=count;policyBatches++;
            peakPolicyBatch=Math.max(peakPolicyBatch,count);priorEvaluationNanos+=System.nanoTime()-policyStarted;
            policyFuture=null;inFlightPolicies=List.of();
        }
        for(var task:pending) if(resolveAsyncPrior(task.policy)) task.policy=null;
        for(var fork:asyncBeliefs.policies) resolveAsyncPrior(fork);
        asyncBeliefs.resolvedPolicies();
        if(policyFuture==null) {
            var distinct=new LinkedHashMap<String,ActionSearch.Fork>();
            for(var task:pending) if(task.policy!=null) distinct.putIfAbsent(task.policy.information,task.policy);
            for(var fork:asyncBeliefs.policies) distinct.putIfAbsent(fork.information,fork);
            var batch=distinct.values().stream().limit(batchSize).toList();
            if(!batch.isEmpty()) {
                // Snapshot inputs; the inference thread never touches tree/fork statistics.
                var observations=batch.stream().map(f -> f.pendingPolicy).toList();
                inFlightPolicies=batch;policyStarted=System.nanoTime();
                var evaluator=parallel.policy;long limit=deadline();
                policyFuture=parallel.infer(() -> evaluator.evaluate(observations,limit));
            }
        }
    }
    boolean resolveAsyncPrior(ActionSearch.Fork fork) {
        var scores=root.policyPriors.get(fork.information);
        if(scores==null) return false;
        fork.priors=scores;
        var ordered=new ArrayList<>(fork.choices);ordered.sort(Comparator.comparingDouble(a -> -scores.get(a)));
        fork.choices=List.copyOf(ordered);fork.pendingPolicy=null;return true;
    }
    static boolean failed(Round round) {
        return round.tasks.stream().anyMatch(t -> t.finished && t.value==null);
    }
    void finishReadyRounds(List<Round> rounds) {
        for(var iterator=rounds.iterator();iterator.hasNext();) {
            Round round=iterator.next();
            boolean failed=failed(round);
            if(failed || round.tasks.stream().allMatch(t -> t.finished)) {
                if(failed) cancelledPairedTasks+=(int)round.tasks.stream().filter(t -> !t.finished).count();
                finish(round);iterator.remove();
            }
        }
    }
    void advanceRounds(List<Round> rounds) {
        if(parallel!=null) parallel.collect(this,rounds);
        var ordered=completionOrder(rounds);
        if(!ordered.isEmpty() && ordered.get(0)!=rounds.get(0)) completionPriorityCycles++;
        for(Round round:ordered) {
            long started=System.nanoTime();int nodes=budget.nodes;
            try {
                for(Task task:round.tasks) {
                    if(failed(round)) break;
                    if(!task.finished && task.leaf==null && task.opposing==null && task.policy==null && withinDeadline()) {
                        boolean previous=SearchModel.DEFER_PRIORS.get();
                        try {SearchModel.DEFER_PRIORS.set(deferPriors);advance(task);}
                        finally {SearchModel.DEFER_PRIORS.set(previous);}
                    }
                }
            } finally {round.workNanos+=System.nanoTime()-started;round.replayNodes+=budget.nodes-nodes;}
        }
        // Do not evaluate leaves or plan private replies for a paired round
        // that can no longer contribute even one complete observation.
        finishReadyRounds(rounds);
        var pending=completionOrder(rounds).stream().flatMap(r -> r.tasks.stream()).filter(t -> t.policy!=null).toList();
        if(parallel!=null) {
            try {asyncPriors(pending);}
            catch(ActionSearch.Cut cut) {
                inferenceFailed=true;
                budget.failures.merge(cut.reason,1,Integer::sum);
                for(var task:pending) {task.policy=null;task.finished=true;}
                finishReadyRounds(rounds);
            }
            return;
        }
        if(!pending.isEmpty()) {
            long started=System.nanoTime();
            try {
                int count=SearchModel.evaluatePriors(pending.stream().map(t -> t.policy).distinct().toList(),root,batchSize,deadline());
                policyObservations+=count;policyBatches+=(count+batchSize-1)/batchSize;
                peakPolicyBatch=Math.max(peakPolicyBatch,Math.min(count,batchSize));
                for(var task:pending) task.policy=null;
            } catch(ActionSearch.Cut cut) {
                budget.failures.merge(cut.reason,1,Integer::sum);
                for(var task:pending) {task.policy=null;task.finished=true;}
                finishReadyRounds(rounds);
            } finally {priorEvaluationNanos+=System.nanoTime()-started;}
        }
    }
    void finish(Round round) {
        boolean complete=round.tasks.stream().allMatch(t -> t.value!=null);
        long now=System.nanoTime();
        String cause=now>=budget.deadline?"wallDeadline":now>=deadline()?"stallDeadline":"other";
        deadlineWork.round(complete,round.tasks.size(),(int)round.tasks.stream().filter(t -> t.value!=null).count(),
            round.replayNodes,round.workNanos,cause);
        beliefBudget.round(complete,round.discovery,round.replayNodes,
            (int)round.tasks.stream().filter(t -> t.value!=null).count(),round.workNanos,System.nanoTime()-round.started);
        if(!complete) {
            String disposition=budget.nodes>=budget.max || System.nanoTime()>=budget.deadline?"deferredParentExhaustedPlans":
                failed(round)?"deferredCancelledPlans":"deferredSearchStoppedPlans";
            for(Task task:round.tasks) if(task.opposing!=null && deferredPlans.containsKey(task.opposing.information))
                beliefBudget.closeDeferred(task.opposing.information,disposition);
        }
        round.edge.pending-=samples;
        if(complete) {
            long elapsed=System.nanoTime()-round.started;
            completedRoundNanos+=elapsed;
            round.edge.completedRoundNanos+=elapsed;round.edge.completedRoundCount++;
            // Cached selection visits must not price an expensive new replay.
            if(round.replayNodes>0) {
                replayRoundNanos+=elapsed;replayRoundCount++;
                round.edge.replayRoundNanos+=elapsed;round.edge.replayRoundCount++;
            }
            double sum=round.tasks.stream().mapToDouble(t -> t.value).sum();
            var path=round.tasks.stream().map(t -> t.replayKey).toList();
            if(budget.compareResolvedOutcomes && round.tasks.stream().allMatch(t -> t.terminal || t.fullySpecified)
                    && !round.edge.completedPaths.contains(path) && !round.edge.discoveryPaths.contains(path)) {
                if(round.edge.resolvedEvidence==null) round.edge.resolvedEvidence=new ResolvedOutcome.Evidence(samples);
                round.tasks.forEach(t -> round.edge.resolvedEvidence.add(t.sample,t.resolvedOutcome));
            }
            if(round.discovery) {
                discoveryRounds++;round.edge.discoveryVisits+=samples;round.edge.discoverySum+=sum;
                if(round.stalledDiscovery) stalledDiscoveryCompleted++;
                round.edge.discoveryPaths.add(path);
            } else {
                completedRounds++;
                boolean fresh=round.edge.completedPaths.add(path);
                // Keep whole paired rounds; dropping individual worlds would bias the comparison.
                if(round.tasks.stream().noneMatch(t -> t.commitment!=null && t.commitment.uncommitted())
                        && round.edge.comparablePaths.add(path)) {
                    round.edge.comparableSum+=sum;
                    if(root.kind.equals("priority")) round.edge.recordComparableWorlds(round,samples);
                }
                if(fresh) {
                    cachedPreferenceStreak=0;
                    var plan=round.tasks.get(0).castPlan;
                    // Only commit steps that agree across every simulated world in the round.
                    int common=plan.size();
                    for(var task:round.tasks) {
                        common=Math.min(common,task.castPlan.size());
                        for(int i=0;i<common;i++) if(!plan.get(i).equals(task.castPlan.get(i))) {common=i;break;}
                    }
                    for(var task:round.tasks) if(task.castPlanStatus!=null)
                        round.edge.castPlanDiagnostics.merge(task.castPlanStatus,1,Integer::sum);
                    if(common>0) {
                        var agreed=plan.subList(0,common);
                        if(round.tasks.stream().allMatch(task -> task.castPackageComplete && task.castPlan.size()==agreed.size()))
                            round.edge.addCastPackage(List.copyOf(agreed),sum/samples);
                        var legacy=CastPlanWitnesses.legacyPrefix(agreed);
                        if(!legacy.isEmpty()) round.edge.addCastPlan(List.copyOf(legacy),sum/samples);
                    } else if(round.tasks.stream().anyMatch(task -> !task.castPlan.isEmpty()))
                        round.edge.castPlanDiagnostics.merge(round.tasks.stream().anyMatch(task -> task.castPlan.isEmpty())
                            ?"round_missing_world_plan":"round_different_first_step",1,Integer::sum);
                }
                if(round.edge.visits<samples*ROOT_WARMUP_ROUNDS) completedWarmupRounds++;
                else {
                    completedPreferenceRounds++;
                    if(!fresh) {reusedPreferenceRounds++;cachedPreferenceStreak++;}
                }
                round.edge.visits+=samples;round.edge.sum+=sum;
            }
            for(Task task:round.tasks) {
                if(round.discovery) continue;
                round.edge.continuationTrace.add(task.sample,task.continuationTrace);
                if(task.rollbackBoundaryValuation) round.edge.rollbackBoundaryVisits++;
                if(task.rollbackContinuation) round.edge.rollbackContinuationVisits++;
                round.edge.cachedReplayHits+=task.cachedReplayHits;
                round.edge.minimumSelectedDepth=round.edge.minimumSelectedDepth==0?task.selectedDepth:
                    Math.min(round.edge.minimumSelectedDepth,task.selectedDepth);
                round.edge.maximumSelectedDepth=Math.max(round.edge.maximumSelectedDepth,task.selectedDepth);
                var commitment=task.commitment;
                if(commitment!=null && commitment.observed()) {
                    if(commitment.committed()) round.edge.committedVisits++;
                    else if(commitment.uncommitted()) {
                        round.edge.uncommittedVisits++;
                        round.edge.rollbackBoundary.add(commitment.rollbackBoundary());
                        if(commitment.otherCommitted()) round.edge.uncommittedOtherVisits++;
                        else if(commitment.observerState()==null) {
                            round.edge.uncommittedUnavailableVisits++;
                            round.edge.unavailableReasons.merge(commitment.unavailableReason(),1,Integer::sum);
                        } else round.edge.rollbackStates.merge(new RollbackState(task.sample,commitment.observerState(),
                            commitment.observation()==null?commitment.observerSections():Map.of(),commitment.observation()),1,Integer::sum);
                    } else round.edge.unobservedCommitmentVisits++;
                } else round.edge.unobservedCommitmentVisits++;
                if(commitment!=null && commitment.pass() && commitment.observerState()!=null)
                    passStates.computeIfAbsent(task.sample,k -> new HashMap<>())
                        .putIfAbsent(commitment.observerState(),new ComparisonState(commitment.observation()==null?commitment.observerSections():Map.of(),commitment.observation()));
                if(task.terminal) round.edge.terminalVisits++;
                else if(task.fullySpecified) round.edge.fullySpecifiedLeafVisits++;
                else round.edge.scriptedLeafVisits++;
            }
        } else {
            if(round.discovery) abortedDiscoveryRounds++;else abortedRounds++;
            round.edge.failures++;
            // A censored pair's elapsed work is a retry cost observation,
            // never a strategic value or a completed coverage round.
            if(round.replayNodes>0)
                round.edge.incompleteRoundNanos=Math.max(round.edge.incompleteRoundNanos,now-round.started);
            // Root comparisons require every configured world. A root with an
            // exhausted world cannot finish another complete round this query.
            round.edge.exhausted=round.tasks.stream().anyMatch(t -> exhaustedPaths.contains(
                new ReplayKey(t.sample,List.of(round.edge.action))));
        }
        for(Task task:round.tasks) for(Edge edge:task.reservations) {
            edge.pending--;
            if(complete) {
                if(round.discovery) {edge.discoveryVisits++;edge.discoverySum+=task.value;}
                else {edge.visits++;edge.sum+=task.value;}
            } else edge.failures++;
        }
    }
    int[] tactical(Game game,List<ActionSearch.Answer> choices) {
        boolean previous=SearchModel.PROOF_ONLY.get();
        if(SearchModel.POLICY.get()!=null) SearchModel.PROOF_ONLY.set(true);
        try {return tacticalProofs(game,choices);}
        finally {SearchModel.PROOF_ONLY.set(previous);}
    }
    int[] tacticalProofs(Game game,List<ActionSearch.Answer> choices) {
        int[] proof=new int[choices.size()];
        // Reserve at most a quarter of the shared budget for complete shallow
        // tactical checks. Only these checks may emit terminal proof scores.
        var share=budget.share(budget.max/4,Math.max(1,(int)Math.min(50,(budget.deadline-System.nanoTime())/4000000)));
        var tree=new SearchTree(root,observer,knowledge,share);
        int limit=Math.min(2,depth);
        try {
            // One fixed shallow sweep, not the retired iterative root search.
            // Each action gets the same remaining-budget share and all worlds.
            var values=new Double[choices.size()][samples];
            for(int i=0;i<choices.size();i++) {
                int remaining=choices.size()-i;
                int nodes=(share.max-share.nodes)/remaining;
                int millis=Math.max(1,(int)((share.deadline-System.nanoTime())/1000000/remaining));
                if(nodes==0 || System.nanoTime()>=share.deadline) break;
                var child=share.share(nodes,millis);
                var worlds=new ArrayList<SearchTree.World>();
                for(int sample=0;sample<samples;sample++) worlds.add(new SearchTree.World(sample,List.of(choices.get(i))));
                var resolved=tree.solve(worlds,limit,child);
                share.nodes+=child.nodes;
                child.failures.forEach((key,value) -> share.failures.merge(key,value,Integer::sum));
                if(resolved!=null) for(int sample=0;sample<samples;sample++) values[i][sample]=resolved.get(sample);
            }
            int mask=ActionSearch.sharedSamples(values,samples,samples==1?1:2);
            tacticalSamples=Integer.bitCount(mask);tacticalDepth=mask==0?0:limit;
            for(int i=0;i<choices.size();i++) if(mask!=0 && ActionSearch.covers(values[i],mask)) {
                double mean=0,variance=0;
                for(int s=0;s<samples;s++) if((mask&(1<<s))!=0) mean+=values[i][s]/tacticalSamples;
                for(int s=0;s<samples;s++) if((mask&(1<<s))!=0) variance+=Math.pow(values[i][s]-mean,2);
                tacticalFallback.add(EngineMain.map("action",choices.get(i).action(),"value",choices.get(i).value(),
                    "score",mean,"sampleCount",tacticalSamples,"completedDepth",limit,
                    "scoreStdError",tacticalSamples>1?Math.sqrt(variance/(tacticalSamples-1)/tacticalSamples):0.));
            }
            int all=(1<<samples)-1;
            for(int i=0;i<proof.length;i++) if(ActionSearch.covers(values[i],all)) {
                if(Arrays.stream(values[i]).allMatch(v -> v>999000)) proof[i]=1;
                else if(Arrays.stream(values[i]).allMatch(v -> v< -999000)) proof[i]=-1;
            }
        } catch(ActionSearch.Cut ex) {share.failures.merge(ex.reason,1,Integer::sum);}
        budget.nodes+=share.nodes;
        share.failures.forEach((k,v) -> budget.failures.merge(k,v,Integer::sum));
        retainTacticalCache(tree);
        if(root.ordering.size()>2048) root.ordering.clear();
        return proof;
    }
    void retainTacticalCache(SearchTree tree) {
        // Portable proof probes use the same frozen evaluator/horizon as PUCT.
        // Reuse only validated depth-independent, root-observer work. Unified
        // proof probes deliberately use neutral values/priors, so cannot seed
        // main-network evaluation.
        if(SearchModel.POLICY.get()!=null) return;
        for(var entry:tree.cache.entrySet()) {
            var key=entry.getKey();
            if(key.belief()!=null) continue;
            var replayKey=new ReplayKey(key.sample(),key.path());
            // Coverage starts at depth 1. A fork first exposed at depth 2
            // would bypass that cap if imported into the shallow pass.
            if(key.depth()==1 && entry.getValue() instanceof ActionSearch.Fork fork && fork.reusable)
                sharedForks.putIfAbsent(replayKey,fork);
            else if(entry.getValue() instanceof SearchTree.Leaf leaf && leaf.depthIndependent)
                sharedLeaves.putIfAbsent(replayKey,leaf);
        }
    }
    Map<String,Object> commitmentEvidence(Edge edge) {
        int equivalent=0,missing=0,mismatched=0,fingerprintsUnavailable=0,unpartitioned=0;
        var differences=new TreeMap<String,Integer>();
        var battlefieldFields=new TreeMap<String,Integer>();
        int battlefieldAdded=0,battlefieldRemoved=0,battlefieldChanged=0,battlefieldUnavailable=0;
        for(var entry:edge.rollbackStates.entrySet()) {
            var state=entry.getKey();int visits=entry.getValue();
            var references=passStates.getOrDefault(state.sample(),Map.of());
            if(references.isEmpty()) {missing+=visits;continue;}
            if(references.containsKey(state.observerState())) {equivalent+=visits;continue;}
            mismatched+=visits;
            List<String> closest=null;
            RollbackDiagnostics.Snapshot closestObservation=null;
            // Diagnostics only. Match the same world, never borrow another
            // world's pass. Ties are stable; no field values/hashes escape.
            for(var reference:new TreeMap<>(references).values()) {
                if(state.sections().isEmpty() || reference.sections().isEmpty()) continue;
                var fields=new TreeSet<>(state.sections().keySet());fields.addAll(reference.sections().keySet());
                var changed=fields.stream().filter(k -> !Objects.equals(state.sections().get(k),reference.sections().get(k))).toList();
                if(closest==null || changed.size()<closest.size()) {closest=changed;closestObservation=reference.observation();}
            }
            if(closest==null) fingerprintsUnavailable+=visits;
            else if(closest.isEmpty()) unpartitioned+=visits;
            else {
                for(String field:closest) differences.merge(field,visits,Integer::sum);
                if(closest.contains("view.players.battlefield")) {
                    if(state.observation()==null || closestObservation==null || !state.observation().battlefieldAvailable()
                            || !closestObservation.battlefieldAvailable()) battlefieldUnavailable+=visits;
                    else {
                        var diff=RollbackDiagnostics.difference(state.observation(),closestObservation);
                        for(String field:diff.battlefieldFields()) battlefieldFields.merge(field,visits,Integer::sum);
                        battlefieldAdded+=diff.added()*visits;battlefieldRemoved+=diff.removed()*visits;battlefieldChanged+=diff.changed()*visits;
                    }
                }
            }
        }
        var misses=EngineMain.map("schemaVersion",1,"otherCommittedVisits",edge.uncommittedOtherVisits,
            "observerStateUnavailableVisits",edge.uncommittedUnavailableVisits,"missingPassReferenceVisits",missing,
            "observerStateMismatchVisits",mismatched,"observerStateUnavailableReasons",new TreeMap<>(edge.unavailableReasons),
            "closestPassDifferenceVisits",differences,"fingerprintUnavailableVisits",fingerprintsUnavailable,
            "unpartitionedMismatchVisits",unpartitioned,"differenceReference","closest_same_sample_completed_pass_by_section_count",
            "closestPassBattlefieldFields",battlefieldFields,"closestPassBattlefieldAdded",battlefieldAdded,
            "closestPassBattlefieldRemoved",battlefieldRemoved,"closestPassBattlefieldChanged",battlefieldChanged,
            "battlefieldDetailsUnavailableVisits",battlefieldUnavailable);
        return EngineMain.map("schemaVersion",1,"scope","initial_priority_action",
            "equivalence","observer_view_same_sample","committedVisits",edge.committedVisits,
            "uncommittedVisits",edge.uncommittedVisits,"unobservedVisits",edge.unobservedCommitmentVisits,
            "passEquivalentUncommittedVisits",equivalent,"passEquivalenceMisses",misses,"rollbackBoundary",edge.rollbackBoundary.dto());
    }
    static int minimumRootRounds(Node node,int samples) {
        return node.edges.values().stream().mapToInt(e -> e.visits/samples).min().orElse(0);
    }
    static List<Map<String,Object>> resolvedDominance(Node node) {
        var result=new ArrayList<Map<String,Object>>();
        for(var worse:node.edges.values()) {
            if(worse.resolvedEvidence==null) continue;
            var preferred=node.edges.values().stream().filter(better -> better!=worse && better.resolvedEvidence!=null
                    && better.resolvedEvidence.dominates(worse.resolvedEvidence))
                .map(better -> better.action.dto()).toList();
            if(!preferred.isEmpty()) result.add(EngineMain.map("action",worse.action.action(),
                "value",worse.action.value(),"preferred",preferred));
        }
        return result;
    }

    static boolean balancedRootComparison(Node node,int samples,int[] proof) {
        return minimumRootRounds(node,samples)>=ROOT_WARMUP_ROUNDS
            || Arrays.stream(proof).anyMatch(p -> p==1)
            || Arrays.stream(proof).allMatch(p -> p==-1);
    }
    static double rootVisitValueGap(Node node,int[] proof) {
        if(Arrays.stream(proof).anyMatch(p -> p==1)) return 0.;
        List<Edge> compared=new ArrayList<>();int index=0;
        for(Edge edge:node.edges.values()) {
            if(proof[index++]!=-1 && edge.visits>0) compared.add(edge);
        }
        int maximum=compared.stream().mapToInt(e -> e.visits).max().orElse(0);
        double favored=compared.stream().filter(e -> e.visits==maximum).mapToDouble(Edge::mean).max().orElse(0.);
        double best=compared.stream().mapToDouble(Edge::mean).max().orElse(favored);
        return Math.max(0.,best-favored);
    }
    static void tieDiagnostics(Node node,int[] proof,boolean balanced,Map<String,Object> result) {
        boolean estimated=balanced && node.edges.size()>=2 && Arrays.stream(proof).allMatch(p -> p==0)
            && node.edges.values().stream().allMatch(e -> e.visits>0);
        var means=node.edges.values().stream().mapToDouble(Edge::mean).summaryStatistics();
        double spread=means.getMax()-means.getMin();
        result.put("rootVisitTie",estimated?node.edges.values().stream().mapToInt(e -> e.visits).distinct().count()==1:null);
        result.put("rootValueTie",estimated?spread<ROOT_VISIT_VALUE_TOLERANCE:null);
        result.put("rootValueSpread",estimated?spread:null);
        result.put("rootValueTieTolerance",ROOT_VISIT_VALUE_TOLERANCE);
    }
    static boolean rootPreferenceSettled(Node node,int[] proof) {
        if(rootVisitValueGap(node,proof)>=ROOT_VISIT_VALUE_TOLERANCE) return false;
        int maximum=node.edges.values().stream().mapToInt(e -> e.visits).max().orElse(0);
        var tied=node.edges.values().stream().filter(e -> e.visits==maximum)
            .mapToDouble(Edge::mean).summaryStatistics();
        // Uniform warmup is not yet a preference when tied roots have
        // materially different consequences. Let PUCT break that tie first.
        return tied.getCount()<2 || tied.getMax()-tied.getMin()<ROOT_VISIT_VALUE_TOLERANCE;
    }
    void search(Game game,List<ActionSearch.Answer> choices,Map<String,Object> result) {
        search(game,choices,result,Map.of());
    }
    static Map<String,Object> depthReport(int limit,Map<String,Object> result) {
        return EngineMain.map("depthLimit",limit,"supported",result.get("supported"),
            "algorithm",result.get("algorithm"),"fallbackReason",result.get("fallbackReason"),
            "reason",result.get("reason"),"minimumRootRounds",result.get("minimumRootRounds"),
            "minimumComparableRootRounds",result.get("minimumComparableRootRounds"),
            "comparableRootActions",result.get("comparableRootActions"),
            "completedRounds",result.get("completedRounds"),"abortedRounds",result.get("abortedRounds"),
            "completedWarmupRounds",result.get("completedWarmupRounds"),
            "completedPreferenceRounds",result.get("completedPreferenceRounds"),
            "cachedSettlementRounds",result.get("cachedSettlementRounds"),
            "rootVisitTie",result.get("rootVisitTie"),"rootValueTie",result.get("rootValueTie"),
            "rootValueSpread",result.get("rootValueSpread"),
            "cancelledPairedTasks",result.get("cancelledPairedTasks"),
            "stoppedIncompleteRootCoverage",result.get("stoppedIncompleteRootCoverage"),
            "discoveryRounds",result.get("discoveryRounds"),
            "stalledDiscoveryAttempts",result.get("stalledDiscoveryAttempts"),
            "stalledDiscoveryCompleted",result.get("stalledDiscoveryCompleted"),
            "abortedDiscoveryRounds",result.get("abortedDiscoveryRounds"),
            "deadlineAdmissionsSkipped",result.get("deadlineAdmissionsSkipped"),
            "beliefPlanningBudget",result.get("beliefPlanningBudget"),
            "pairedRootCost",result.get("pairedRootCost"),
            "elapsedMs",result.get("elapsedMs"),"evaluatedNodes",result.get("evaluatedNodes"),
            "policyBatches",result.get("policyBatches"),"policyObservations",result.get("policyObservations"),
            "peakPolicyBatch",result.get("peakPolicyBatch"),"mctsTimingMs",result.get("mctsTimingMs"),
            "discardedRollouts",result.get("discardedRollouts"),
            "scriptedCompletionFailures",result.get("scriptedCompletionFailures"),
            "fullySpecifiedLeafVisits",result.get("fullySpecifiedLeafVisits"),
            "scriptedLeafVisits",result.get("scriptedLeafVisits"),"terminalVisits",result.get("terminalVisits"),
            "rollbackBoundaryVisits",result.get("rollbackBoundaryVisits"),
            "rollbackContinuationVisits",result.get("rollbackContinuationVisits"),
            "replayPhaseTimingMs",result.get("replayPhaseTimingMs"),
            "replayPhaseCounts",result.get("replayPhaseCounts"),"deadlineWork",result.get("deadlineWork"),"legalityCopyProfile",result.get("legalityCopyProfile"));
    }
    void searchWithCoverage(Game game,List<ActionSearch.Answer> choices,Map<String,Object> result,
                            Map<ActionSearch.Answer,Double> rootPriors) {
        if(depth==1) {
            search(game,choices,result,rootPriors);
            result.put("selectedDepthLimit",depth);result.put("attemptedDepthLimit",depth);
            result.put("retainedShallowComparison",false);
            result.put("depthPasses",List.of(depthReport(depth,result)));return;
        }
        // One decision owns one bounded worker pool. Passes retain isolated
        // replay state and profiles without recreating ten threads per depth.
        try(var pipeline=budget.workers>1?new ParallelSearch(budget.workers):null) {
            searchDepthPasses(game,choices,result,rootPriors,pipeline);
        }
    }
    private static int comparableRootActions(Map<String,Object> result) {
        return result==null?0:((Number)result.getOrDefault("comparableRootActions",0)).intValue();
    }
    boolean priorityRoot() {return "priority".equals(root.kind);}
    boolean selectiveRoot(int width) {return priorityRoot() && width>2;}
    static Edge selectPriorityRoot(Node node,UUID observer,java.util.function.Predicate<Edge> allowed) {
        java.util.function.Predicate<Edge> eligible=e -> !e.exhausted && e.pending==0 && allowed.test(e);
        // Seed two alternatives before concentrating work. A pending first pair
        // reserves a seed slot but is never evidence, and never gates PUCT.
        long seeded=node.edges.values().stream().filter(e -> !e.comparablePaths.isEmpty()
            || e.visits==0 && e.pending>0).count();
        if(seeded<2) {
            var fresh=node.edges.values().stream().filter(eligible).filter(e -> e.visits==0)
                .min(Comparator.comparingInt((Edge e) -> e.failures)
                    .thenComparing(e -> !(e.action.action().equals("sendPlayerBoolean") && Boolean.FALSE.equals(e.action.value())))
                    .thenComparing(Comparator.comparingDouble((Edge e) -> e.prior).reversed())).orElse(null);
            if(fresh!=null) return fresh;
        }
        return node.selectPuct(observer,eligible);
    }
    private void searchDepthPasses(Game game,List<ActionSearch.Answer> choices,Map<String,Object> result,
                                   Map<ActionSearch.Answer,Double> rootPriors,ParallelSearch pipeline) {
        // Prove tactics once, then deepen geometrically. Each pass has fresh
        // statistics at one common depth; only validated replay forks transfer.
        rootProofs=tactical(game,choices);
        var reports=new ArrayList<Map<String,Object>>();
        var telemetry=new ArrayList<Map<String,Object>>();
        Map<String,Object> selected=null,last=null;
        int selectedDepth=1,attemptedDepth=1;
        long planning=0,evaluation=0,priorEvaluation=0;
        boolean selective=selectiveRoot(choices.size());
        int required=selective?2:choices.size();
        for(int limit=1;limit<=depth && available();limit=Math.min(depth,limit*2)) {
            int remaining=budget.max-budget.nodes;
            boolean finalPass=limit==depth;
            // Give paired coverage first claim on both shared budgets. A
            // coverage pass stops once its preference is usable, leaving only
            // genuinely unused work for deepening rather than stranding replay
            // slots in a smaller, uncovered pass.
            int allowance=remaining;
            long nanos=Math.max(0,budget.deadline-System.nanoTime());
            // Coverage already stops when a usable shallow preference is
            // complete. A shorter child deadline can kill an in-flight paired
            // sweep while the parent still has time; leave all remaining wall
            // time available and deepen only with the time actually left.
            int millis=Math.max(1,(int)(nanos/1000000L));
            var share=budget.share(allowance,millis);
            var pass=new InformationSetMcts(root,observer,knowledge,share,limit,samples,batchSize);
            pass.parallel=pipeline;pass.warmStart=warmStart;
            pass.sharedForks=sharedForks;pass.sharedLeaves=sharedLeaves;
            // Replay outcomes are keyed by depth, world and private belief.
            // Reuse engine work, never minimax bounds, root visits or failures.
            pass.planner.cache=planner.cache;
            pass.rootProofs=rootProofs;pass.coveragePass=!finalPass;pass.deferPriors=deferPriors;
            pass.tacticalSamples=tacticalSamples;pass.tacticalDepth=tacticalDepth;
            pass.tacticalFallback.addAll(tacticalFallback);
            last=new LinkedHashMap<>(result);
            long passStarted=System.nanoTime();
            try {pass.search(game,choices,last,rootPriors);}
            finally {
                budget.nodes+=share.nodes;
                share.failures.forEach((k,v) -> budget.failures.merge(k,v,Integer::sum));
            }
            attemptedDepth=limit;
            reports.add(depthReport(limit,last));telemetry.add(last);
            planning+=pass.beliefPlanningNanos;evaluation+=pass.leafEvaluationNanos;priorEvaluation+=pass.priorEvaluationNanos;
            boolean comparable=Boolean.TRUE.equals(last.get("supported"))
                && "information_set_puct_with_belief_minimax".equals(last.get("algorithm"))
                && ((Number)last.get("minimumRootRounds")).intValue()>=ROOT_WARMUP_ROUNDS;
            // Priority replay can use a covered comparison even when raw visit counts
            // disagree with value. A deeper partial menu must not replace that evidence.
            int compared=comparableRootActions(last), previousCompared=comparableRootActions(selected);
            boolean coveredPriority=priorityRoot() && compared>=required;
            boolean keepCoveredPriority=priorityRoot() && previousCompared>=required && compared<previousCompared;
            if(!keepCoveredPriority && (selected==null || comparable || !Boolean.TRUE.equals(selected.get("supported"))
                    || coveredPriority && (selective || previousCompared<required))) {
                selected=last;selectedDepth=limit;
            }
            // Retain completed shallow evidence when deeper work is incomplete.
            // A failed scripted horizon is different: an explicit deeper choice
            // can avoid that failed continuation, but must earn its own coverage.
            // Exact proof fallbacks remain valid without pretending to be visits.
            boolean proven=Arrays.stream(rootProofs).anyMatch(p -> p==1)
                || Arrays.stream(rootProofs).allMatch(p -> p==-1);
            if(finalPass || proven && Boolean.TRUE.equals(last.get("supported"))) break;
            if(selective) comparable=coveredPriority;
            if(!comparable) {
                if(Boolean.TRUE.equals(selected.get("supported"))) break;
                // Extra depth can replace a failed completion script, but is
                // not a remedy for missing paired coverage from resource or
                // encoding failures. Retain abstention, not partial visits.
                String admission=pass.rejectedDepthAdmission(choices.size(),Math.min(depth,limit*2),last,
                    share.nodes,System.nanoTime()-passStarted,budget.max-budget.nodes,budget.deadline-System.nanoTime());
                if(admission!=null) {
                    selected.put("deepeningDeferred",true);
                    selected.put("deferredDepthLimit",Math.min(depth,limit*2));
                    selected.put("depthAdmissionReason",admission);break;
                }
                continue;
            }
            int nextLimit=Math.min(depth,limit*2);
            String admission=depthAdmission(required,limit,nextLimit,pass.completedRounds+pass.discoveryRounds,
                share.nodes,System.nanoTime()-passStarted,budget.max-budget.nodes,budget.deadline-System.nanoTime());
            if(admission!=null) {
                selected.put("deepeningDeferred",true);selected.put("deferredDepthLimit",nextLimit);
                selected.put("depthAdmissionReason",admission);break;
            }
        }
        if(selected==null) {
            // Even an already-expired budget must return a normal diagnostic
            // result, without fabricating coverage or a retained comparison.
            search(game,choices,result,rootPriors);
            result.put("selectedDepthLimit",depth);result.put("attemptedDepthLimit",depth);
            result.put("retainedShallowComparison",false);
            result.put("depthPasses",List.of(depthReport(depth,result)));return;
        }
        result.clear();result.putAll(selected);
        boolean retained=selected!=last;
        result.put("selectedDepthLimit",selectedDepth);result.put("attemptedDepthLimit",attemptedDepth);
        result.put("retainedShallowComparison",retained);
        result.put("depthPasses",reports);
        var threadProfiles=telemetry.stream().map(pass -> pass.get("threadProfile")).filter(Objects::nonNull).toList();
        if(!threadProfiles.isEmpty()) result.put("threadProfiles",threadProfiles);
        if(retained) result.put("deeperSearchReason",last.getOrDefault("fallbackReason",
            last.getOrDefault("reason","incomplete_deeper_comparison")));
        if(selectedDepth<depth) result.put("truncated",true);
        // Runtime totals span all passes. Completed preference and discovery
        // evidence belongs only to the selected pass, like its candidates.
        for(String key:List.of("cacheHits","crossDepthReplayHits","crossDepthLeafHits","replayWorkCacheHits",
                "leafBatches","beliefLeafBatches","policyBatches","policyObservations","redirectedCachedTraversal",
                "beliefDepthCacheHits","beliefAlphaBetaCutoffs","completedBeliefPlans","shallowBeliefPlans",
                "incompleteBeliefDeepenings","exhaustedPaths","skippedFailedPaths",
                "opponentBeliefPlans","cancelledPairedTasks","rootWarmupWaits",
                "abortedDiscoveryRounds","deadlineAdmissionsSkipped","completionPressureCycles","completionPriorityCycles"))
            result.put(key,telemetry.stream().mapToInt(p -> ((Number)p.get(key)).intValue()).sum());
        if(budget.workers>1) for(String key:List.of("asyncBeliefReplaysSubmitted","asyncBeliefReplaysCompleted","asyncBeliefWaits"))
            result.put(key,telemetry.stream().mapToInt(p -> ((Number)p.getOrDefault(key,0)).intValue()).sum());
        for(String key:List.of("peakPendingRootRounds","peakLeafBatch","peakBeliefLeafBatch","peakPolicyBatch","maximumSelectedDepth"))
            result.put(key,telemetry.stream().mapToInt(p -> ((Number)p.get(key)).intValue()).max().orElse(0));
        for(String key:List.of("stoppedCachedTraversal","stoppedIncompleteRootCoverage"))
            result.put(key,telemetry.stream().anyMatch(p -> Boolean.TRUE.equals(p.get(key))));
        result.put("mctsTimingMs",EngineMain.map("beliefPlanning",planning/1000000.,"leafEvaluation",evaluation/1000000.,
            "priorEvaluation",priorEvaluation/1000000.));
        result.put("deadlineWork",SearchDeadlineProfile.aggregate(telemetry));
        result.put("legalityCopyProfile",ActionSearch.copyProfile(budget));
    }
    String rejectedDepthAdmission(int roots,int nextDepth,Map<String,Object> result,
                                  int nodes,long nanos,int remainingNodes,long remainingNanos) {
        // Explicit extra choices can repair a failed neutral completion script.
        // Conflicting but covered visits, however, do not justify a deeper
        // restart that cannot afford even another complete paired sweep.
        if(!((Map<?,?>)result.get("scriptedCompletionFailures")).isEmpty()) return null;
        if(((Number)result.get("minimumRootRounds")).intValue()<ROOT_WARMUP_ROUNDS)
            return "incomplete_shallow_root_coverage";
        return depthAdmission(roots,depth,nextDepth,completedRounds+discoveryRounds,
            nodes,nanos,remainingNodes,remainingNanos);
    }
    static String depthAdmission(int roots,int previousDepth,int nextDepth,int rounds,int nodes,long nanos,
                                 int remainingNodes,long remainingNanos) {
        if(rounds==0) return "no_completed_round_cost";
        // Lower-bound estimate from observed paired throughput, scaled by depth.
        // Do not consume the retained shallow comparison's remaining budget on
        // a deeper pass that cannot plausibly complete even balanced warmup.
        double scale=(double)nextDepth/previousDepth*roots*ROOT_WARMUP_ROUNDS/rounds;
        if(remainingNodes<Math.ceil(nodes*scale)) return "insufficient_nodes_for_paired_coverage";
        if(remainingNanos<nanos*scale) return "insufficient_time_for_paired_coverage";
        return null;
    }
    Edge discoveryRoot(Node node) {
        return node.edges.values().stream().filter(e -> !e.exhausted && e.pending==0)
            // An unaffordable weakest root must not block useful novelty on
            // another root or displace a preference round that still fits.
            .filter(this::canStartRound)
            .filter(e -> java.util.stream.IntStream.range(0,samples).anyMatch(s -> hasReplayWork(s,List.of(e.action))))
            .min(Comparator.comparingInt(Edge::uniqueEvidenceRounds)
                .thenComparingInt(e -> e.discoveryVisits).thenComparingInt(e -> e.failures)).orElse(null);
    }
    boolean canDiscover(boolean covering,long pendingDiscovery) {
        // Coverage is compulsory, not a preference phase. It must not fund
        // novelty work before PUCT has completed post-warmup paired rounds.
        // Once most preference rounds merely replay known evidence, devote
        // up to one independent discovery per preference round to unfinished
        // paths. Keep ordinary PUCT visits intact and never fund discovery
        // from warmup, failures, or discovery's own outcomes.
        int divisor=completedPreferenceRounds>=4 && reusedPreferenceRounds*2>=completedPreferenceRounds?1:4;
        return !covering && discoveryRounds+abortedDiscoveryRounds+pendingDiscovery<completedPreferenceRounds/divisor;
    }
    boolean canDiscover(Node node,int[] proof,boolean covering,long pendingDiscovery) {
        // New evidence changes shared Q values without preference visits.
        // Let PUCT reconcile those values before funding more discovery; never
        // fix a visit/value conflict by changing the teacher's acceptance gate.
        return rootPreferenceSettled(node,proof) && canDiscover(covering,pendingDiscovery);
    }
    Edge stalledDiscoveryRoot(Node node,int[] proof) {
        if(parallel==null || minimumRootRounds(node,samples)<ROOT_WARMUP_ROUNDS || budget.max-budget.nodes<samples
                || !canDiscover(node,proof,false,0)) return null;
        var edge=discoveryRoot(node);
        if(edge==null || !canStartRound(edge)) return null;
        long estimate=edge.completedRoundCount==0?0:edge.completedRoundNanos/edge.completedRoundCount;
        return deadline()-System.nanoTime()>=estimate?edge:null;
    }
    boolean cachedTraversalStalled(int roots) {
        // Submitting one slow replay must not reset the allowance for thousands
        // of cheap cached winner visits while its sibling is still running.
        // Only new preference paths reset this allowance: discovery has its
        // own evidence accounting and cannot buy another block of identical
        // winner visits. Retain the existing cancellation/abstention rules.
        return cachedPreferenceStreak>=Math.max(16,roots*samples*4)
            || cacheHits-cacheHitsAtLastReplay>=Math.max(64,roots*samples*4);
    }
    long estimatedRoundNanos(Edge edge) {
        long global=replayRoundCount>=4?replayRoundNanos/replayRoundCount:0;
        long local=edge.replayRoundCount>0?edge.replayRoundNanos/edge.replayRoundCount:
            edge.completedRoundCount>0?edge.completedRoundNanos/edge.completedRoundCount:0;
        return Math.max(local>0?local:global,edge.incompleteRoundNanos);
    }
    boolean canStartRound() {
        int rounds=completedRounds+discoveryRounds;
        long estimate=replayRoundCount>=4?replayRoundNanos/replayRoundCount:
            rounds>=4?completedRoundNanos/rounds:0;
        return deadline()-System.nanoTime()>=estimate;
    }
    boolean canStartRound(Edge edge) {
        // Cached PUCT revisits need no engine slot, even when a fresh paired
        // replay no longer fits. Missing worlds still receive no credit.
        boolean cached=java.util.stream.IntStream.range(0,samples)
            .noneMatch(s -> hasReplayWork(s,List.of(edge.action)));
        return withinDeadline() && (cached || deadline()-System.nanoTime()>=estimatedRoundNanos(edge));
    }
    boolean canAdmitRoot(Edge edge,boolean covering) {
        // Spend mandatory coverage on affordable unfinished roots, never on
        // extra visits to an easy root while a harder root remains uncovered.
        return (!covering || edge.visits<samples*ROOT_WARMUP_ROUNDS) && canStartRound(edge);
    }
    void settleCachedPreferences(Node node,int[] proof) {
        if(minimumRootRounds(node,samples)<ROOT_WARMUP_ROUNDS || node.edges.values().stream()
                .anyMatch(e -> java.util.stream.IntStream.range(0,samples)
                    .anyMatch(s -> hasReplayWork(s,List.of(e.action))))) return;
        // Finish a bounded, genuine PUCT preference phase after a finite tree
        // resolves. Novelty visits and old priors must not lock in a stale
        // winner merely because the cached-traversal guard fired first.
        for(int i=0;i<64 && withinDeadline() && !rootPreferenceSettled(node,proof);i++) {
            var edge=node.selectRoot(observer);
            if(edge==null) break;
            var round=new Round(edge,samples);
            for(var task:round.tasks) {
                task.cachedOnly=true;
                for(int step=0;step<256 && !task.finished && withinDeadline();step++) {
                    advance(task);
                    if(task.leaf!=null || task.policy!=null) break;
                    if(task.opposing!=null) {
                        if(!opposingPlans.containsKey(task.opposing.information)) break;
                        plan(task,1,false);
                    }
                }
            }
            boolean complete=round.tasks.stream().allMatch(t -> t.value!=null);
            round.workNanos=System.nanoTime()-round.started;
            finish(round);
            if(!complete) break;
            cachedSettlementRounds++;
        }
    }
    void search(Game game,List<ActionSearch.Answer> choices,Map<String,Object> result,
                Map<ActionSearch.Answer,Double> rootPriors) {
        if(budget.workers==1) {
            if("1".equals(System.getenv("MTG_AI_SEARCH_PROFILE_THREADS"))) {
                var profile=new SearchThreadProfile(true);
                profile.measure("coordinator",System.nanoTime(),() -> {searchPass(game,choices,result,rootPriors);return null;});
                var timing=profile.snapshot();timing.put("depthLimit",depth);result.put("threadProfile",timing);
            } else searchPass(game,choices,result,rootPriors);
            root.continuations.retain(observer,samples,cache,nodes);
            return;
        }
        boolean ownsPipeline=parallel==null;
        var pipeline=ownsPipeline?new ParallelSearch(budget.workers):parallel;
        try {
            parallel=pipeline;asyncBeliefs=new AsyncBeliefPlanner(this);
            pipeline.profile.measure("coordinator",System.nanoTime(),() -> {
                searchPass(game,choices,result,rootPriors);return null;
            });
            root.continuations.retain(observer,samples,cache,nodes);
            if(pipeline.profile.enabled) {
                var timing=pipeline.profile.snapshot();timing.put("executor",pipeline.activity.snapshot());
                timing.put("depthLimit",depth);result.put("threadProfile",timing);
            }
            result.put("asyncBeliefReplaysSubmitted",asyncBeliefs.submitted);
            result.put("asyncBeliefReplaysCompleted",asyncBeliefs.completed);
            result.put("asyncBeliefWaits",asyncBeliefs.waits);
            result.put("searchWorkers",budget.workers);
            result.put("parallelReplaysSubmitted",pipeline.submitted);
            result.put("parallelReplaysCompleted",pipeline.completed);
            result.put("peakPendingReplays",pipeline.peakPending);
        } finally {
            if(leafFuture!=null) leafFuture.cancel(true);
            if(policyFuture!=null) policyFuture.cancel(true);
            parallel=null;asyncBeliefs=null;leafFuture=null;policyFuture=null;
            inFlightLeaves=List.of();inFlightPolicies=List.of();
            if(ownsPipeline) pipeline.close();else pipeline.nextPass();
        }
    }
    void searchPass(Game game,List<ActionSearch.Answer> choices,Map<String,Object> result,
                    Map<ActionSearch.Answer,Double> rootPriors) {
        long started=System.nanoTime();
        var scriptedBefore=new HashMap<>(budget.scriptedCompletionFailures);
        var phasesBefore=new HashMap<>(budget.phaseNanos);
        var countsBefore=new HashMap<>(budget.phaseCounts);
        var copyCountsBefore=new HashMap<>(budget.legalityCopyCounts);
        var copyNanosBefore=new HashMap<>(budget.legalityCopyNanos);
        int[] proof=rootProofs==null?tactical(game,choices):rootProofs;
        // Legacy portable priors use uniform roots to avoid a coarse category
        // feedback loop. Unified search supplies main-network root priors as
        // well as actor-observed descendant priors.
        Node rootNode=warmNode(new Node(observer,choices,rootPriors),warmStart==null?"":warmStart.information());
        int inheritedVisits=rootNode.edges.values().stream().mapToInt(edge -> edge.inheritedVisits).sum();
        result.put("continuationTreeHit",inheritedVisits>0);
        result.put("continuationReuseMode",inheritedVisits>0?"partial_tree":"fresh");
        result.put("inheritedTreeVisits",inheritedVisits);
        result.put("inheritedEvidenceVisits",0);
        if(inheritedVisits>0) result.put("continuationSource","selection_only_information_set_tree");
        result.put("priorModel",SearchModel.POLICY.get()==null?"portable-descendants-uniform-root":"main-network");
        boolean selective=selectiveRoot(choices.size());
        if(priorityRoot()) result.put("rootSelection",selective?"selective_paired_puct":"balanced_paired_puct");
        // Two bounded waves let simulations refill the frontier while a batch is in flight.
        int width=Math.max(1,(parallel==null?batchSize:Math.max(batchSize*2,budget.workers*2))/samples);
        List<Round> rounds=new ArrayList<>();
        Round lastPlanned=null;
        boolean drainingCached=false,stallWave=false;
        try {
        while(withinDeadline() && !inferenceFailed) {
            // Cached paired rounds can still finish after the final replay
            // slot. Cache misses fail explicitly and existing traversal guards
            // prevent cached-only work from running to the wall-clock limit.
            // Leave time for deeper passes after a useful shallow comparison.
            boolean shallowReady=selective
                ? rootNode.edges.values().stream().filter(e -> !e.comparablePaths.isEmpty()).count()>=2
                    && completedPreferenceRounds>=2
                : minimumRootRounds(rootNode,samples)>=ROOT_WARMUP_ROUNDS
                    && completedRounds>=choices.size()*(ROOT_WARMUP_ROUNDS+1);
            if(coveragePass && shallowReady && (selective || rootPreferenceSettled(rootNode,proof))) break;
            if(!selective && !balancedRootComparison(rootNode,samples,proof) && rootNode.edges.values().stream()
                    .anyMatch(e -> e.exhausted && e.visits<samples*ROOT_WARMUP_ROUNDS)) {
                // No remaining traversal can complete the required root sweep.
                // Keep the same abstention/fallback rules, not more easy visits.
                stoppedIncompleteRootCoverage=true;break;
            }
            if(rounds.isEmpty() && minimumRootRounds(rootNode,samples)>=ROOT_WARMUP_ROUNDS) {
                for(Edge edge:rootNode.edges.values()) edge.replayWorkExhausted=
                    java.util.stream.IntStream.range(0,samples).noneMatch(s -> hasReplayWork(s,List.of(edge.action)));
                // Keep a small preference phase after warmup, but do not burn
                // the remaining budget on a completely resolved finite tree.
                if(completedRounds>=choices.size()*(ROOT_WARMUP_ROUNDS+1)
                        && rootNode.edges.values().stream().allMatch(e -> e.replayWorkExhausted)
                        && rootPreferenceSettled(rootNode,proof)) {
                    stoppedCachedTraversal=true;break;
                }
            }
            // Keep enough cached selections for PUCT to move among branches,
            // but stop spending the whole budget once replay adds no new work.
            if(!drainingCached && cachedTraversalStalled(choices.size())) {
                if(parallel==null) {stoppedCachedTraversal=true;break;}
                drainingCached=true;
                // A stall rescue is a small optional slice, not permission to
                // run every pending sibling to the parent's full deadline.
                long now=System.nanoTime();
                stalledDeadline=Math.min(budget.deadline,now+Math.min(100000000L,Math.max(0,budget.deadline-now)/4));
            }
            if(drainingCached && !withinDeadline()) {stoppedCachedTraversal=true;break;}
            if(drainingCached && rounds.isEmpty()) {
                var edge=stallWave?null:stalledDiscoveryRoot(rootNode,proof);
                if(edge==null) {stoppedCachedTraversal=true;break;}
                // At most one independently funded novelty pair, never another
                // cached preference wave. Every configured world must finish.
                var round=new Round(edge,samples,true);round.stalledDiscovery=true;
                for(var task:round.tasks) task.discover=true;
                rounds.add(round);stallWave=true;stalledDiscoveryAttempts++;
                peakPendingRootRounds=Math.max(peakPendingRootRounds,rounds.size());
            }
            // Refill a bounded wave while inference is pending. Extra
            // same-root pairs reserve distinct frontiers.
            boolean covering=!selective && rootNode.edges.values().stream()
                .anyMatch(e -> !e.exhausted && e.visits<samples*ROOT_WARMUP_ROUNDS);
            int activeWidth=selective || covering?width:coveragePass?1:
                parallel!=null?width:Math.min(width,Math.max(1,choices.size()/2));
            // A progressed round may be waiting on priors/private replies or a
            // slow paired sibling. Refill idle simulation capacity instead of
            // treating any progress as a barrier for the whole wave.
            boolean finishing=shouldFinishPairs(rootNode,rounds);
            if(finishing) completionPressureCycles++;
            while(!drainingCached && !finishing && rounds.size()<activeWidth && (rounds.stream().noneMatch(r -> roundProgress(r)>0)
                    || parallel!=null && parallel.hasCapacity())) {
                if(!canStartRound() && rootNode.edges.values().stream().noneMatch(this::canStartRound)) {
                    deadlineAdmissionsSkipped++;break;
                }
                Edge edge=null;
                List<List<ActionSearch.Answer>> frontiers=null;
                boolean discover=false;
                // Adapt discovery to cached-only preference reuse.
                // Fair discovery targets the weakest distinct-path evidence,
                // but never adds visits to the root preference distribution.
                long pendingDiscovery=rounds.stream().filter(r -> r.discovery).count();
                if(canDiscover(rootNode,proof,covering,pendingDiscovery)) {
                    edge=discoveryRoot(rootNode);
                    if(edge!=null) {redirectedCachedTraversal++;discover=true;}
                }
                java.util.function.Predicate<Edge> eligible=e -> canAdmitRoot(e,covering)
                    && !waitForPendingNovelty(e,rounds,covering,false)
                    && (covering || rounds.isEmpty() || java.util.stream.IntStream.range(0,samples)
                        .anyMatch(s -> hasReplayWork(s,List.of(e.action))));
                if(edge==null) edge=selective?selectPriorityRoot(rootNode,observer,eligible):
                    rootNode.selectRoot(observer,samples*ROOT_WARMUP_ROUNDS,eligible);
                // Only use spare replay capacity for another pair through the
                // same root after warmup, with every world's frontier reserved.
                if(edge==null && !covering && parallel!=null && parallel.hasCapacity()) {
                    var available=new LinkedHashMap<Edge,List<List<ActionSearch.Answer>>>();
                    for(var candidate:rootNode.edges.values()) if(!candidate.exhausted && canStartRound(candidate)) {
                        var paths=freeFrontiers(candidate,rounds);
                        if(paths!=null) available.put(candidate,paths);
                    }
                    edge=selective?rootNode.selectPuct(observer,available::containsKey):
                        rootNode.select(observer,available::containsKey);
                    if(edge!=null) frontiers=available.get(edge);
                }
                if(edge!=null && !canStartRound(edge)) {deadlineAdmissionsSkipped++;break;}
                if(edge==null) {
                    if(covering && !rounds.isEmpty()) rootWarmupWaits++;
                    break;
                }
                if(waitForPendingNovelty(edge,rounds,covering,discover)) {
                    budget.phaseCounts.merge("pendingNoveltyAdmissionWaits",1L,Long::sum);break;
                }
                var round=new Round(edge,samples,discover);
                for(Task task:round.tasks) {
                    task.discover=discover;
                    if(frontiers!=null) task.frontier=frontiers.get(task.sample);
                }
                rounds.add(round);
                peakPendingRootRounds=Math.max(peakPendingRootRounds,rounds.size());
            }
            if(rounds.isEmpty()) break;
            advanceRounds(rounds);
            var tasks=completionOrder(rounds).stream().flatMap(r -> r.tasks.stream()).toList();
            // Flush and commit completed rounds before an expensive private
            // reply plan, excluding counterfactual siblings already cancelled.
            if(!flush(tasks)) break;
            finishReadyRounds(rounds);
            if(withinDeadline()) lastPlanned=planNext(rounds,lastPlanned);
            finishReadyRounds(rounds);
            if(parallel!=null && !coordinatorReady(rounds)
                    && (!parallel.pending.isEmpty() || !parallel.beliefPending.isEmpty() || leafFuture!=null || policyFuture!=null))
                java.util.concurrent.locks.LockSupport.parkNanos(100000L);
        }
        } finally {
            if(drainingCached) stoppedCachedTraversal=true;
            var pending=new LinkedHashMap<String,Long>();
            pending.put("replayJobs",parallel==null?0L:(long)parallel.pending.size());
            pending.put("readyReplayJobs",parallel==null?0L:parallel.pending.values().stream().filter(f -> f.isDone() && !f.isCancelled()).count());
            pending.put("beliefReplayJobs",parallel==null?0L:(long)parallel.beliefPending.size());
            pending.put("readyBeliefReplayJobs",parallel==null?0L:parallel.beliefPending.values().stream()
                .filter(job -> job.future().isDone() && !job.future().isCancelled()).count());
            pending.put("leafObservations",(long)inFlightLeaves.size());
            pending.put("policyObservations",(long)inFlightPolicies.size());
            pending.put("readyInferenceBatches",(leafFuture!=null && leafFuture.isDone() && !leafFuture.isCancelled()?1L:0L)
                +(policyFuture!=null && policyFuture.isDone() && !policyFuture.isCancelled()?1L:0L));
            if(asyncBeliefs!=null) asyncBeliefs.close();
            for(Round round:rounds) finish(round);
            settleCachedPreferences(rootNode,proof);
            result.put("deadlineWork",deadlineWork.snapshot(System.nanoTime(),budget.deadline,pending));
        }
        result.put("cachedSettlementRounds",cachedSettlementRounds);
        for(Edge edge:rootNode.edges.values()) edge.replayWorkExhausted=
            java.util.stream.IntStream.range(0,samples).noneMatch(s -> hasReplayWork(s,List.of(edge.action)));
        List<Map<String,Object>> candidates=new ArrayList<>();
        for(int i=0;i<choices.size();i++) {
            Edge edge=rootNode.edges.get(choices.get(i));
            if(edge.visits==0 && proof[i]==0) continue;
            long failedPaths=exhaustedPaths.stream().filter(k -> !k.path().isEmpty()
                && k.path().get(0).equals(edge.action)).count();
            var candidate=EngineMain.map("action",edge.action.action(),"value",edge.action.value(),
                "score",proof[i]==0?Math.log1p(edge.visits):proof[i]*1000000.,
                "visits",edge.visits,"selectionVisits",edge.visits,
                "evidenceVisits",samples*edge.completedPaths.size(),"meanValue",edge.mean(),"sampleCount",samples,
                "uniquePairedRounds",edge.completedPaths.size(),
                "discoveryVisits",edge.discoveryVisits,"discoveryUniquePairedRounds",edge.discoveryPaths.size(),
                "reusedPairedRounds",edge.visits/samples-edge.completedPaths.size(),
                "cachedReplayHits",edge.cachedReplayHits,
                "replayWorkExhausted",edge.replayWorkExhausted,"failedReplayPaths",failedPaths,
                "replayWorkStatus",failedPaths>0?"failed_paths":edge.replayWorkExhausted?"resolved":"remaining",
                "minimumSelectedDepth",edge.minimumSelectedDepth,"maximumSelectedDepth",edge.maximumSelectedDepth,
                "fullySpecifiedLeafVisits",edge.fullySpecifiedLeafVisits,"scriptedLeafVisits",edge.scriptedLeafVisits,
                "terminalVisits",edge.terminalVisits,"rollbackBoundaryVisits",edge.rollbackBoundaryVisits,
                "rollbackContinuationVisits",edge.rollbackContinuationVisits);
            int comparableRounds=edge.comparablePaths.size();
            candidate.put("comparablePairedRounds",comparableRounds);
            if(comparableRounds>0) candidate.put("comparableMeanValue",edge.comparableSum/(samples*comparableRounds));
            if(edge.worldSums!=null) {
                var worlds=new ArrayList<Double>(samples);var settled=new ArrayList<Double>(samples);
                for(int s=0;s<samples;s++) {
                    worlds.add(edge.worldSums[s]/comparableRounds);
                    settled.add(edge.settledWorldCounts[s]==0?null:edge.settledWorldSums[s]/edge.settledWorldCounts[s]);
                }
                candidate.put("comparableWorldValues",worlds);
                candidate.put("settledWorldValues",settled);
            }
            candidate.put("commitment",commitmentEvidence(edge));
            candidate.put("continuationTrace",edge.continuationTrace.dto());
            if(!edge.castPlanDiagnostics.isEmpty()) candidate.put("castPlanDiagnostics",edge.castPlanDiagnostics);
            var plan=edge.bestCastPackage();
            if(!plan.isEmpty()) {
                candidate.put("castPackageComplete",true);
                candidate.put("comparedCastPackages",edge.castPackages.size());
            } else plan=edge.bestCastPlan();
            if(!plan.isEmpty()) candidate.put("castPlan",CastPlanWitnesses.dto(plan));
            if(proof[i]!=0) candidate.put("provenOutcome",proof[i]);
            candidates.add(candidate);
        }
        if(budget.compareResolvedOutcomes) {
            var dominance=resolvedDominance(rootNode);
            if(!dominance.isEmpty()) result.put("resolvedDominance",dominance);
        }
        result.put("rollbackBoundaryVisits",rootNode.edges.values().stream().mapToInt(e -> e.rollbackBoundaryVisits).sum());
        result.put("rollbackContinuationVisits",rootNode.edges.values().stream().mapToInt(e -> e.rollbackContinuationVisits).sum());
        result.put("beliefPlanningBudget",beliefBudget.dto());
        result.put("pairedRootCost",beliefBudget.roundCostDto());
        result.put("mctsTimingMs",EngineMain.map("beliefPlanning",beliefPlanningNanos/1000000.,
            "leafEvaluation",leafEvaluationNanos/1000000.,"priorEvaluation",priorEvaluationNanos/1000000.));
        result.put("algorithm","information_set_puct_with_belief_minimax");
        result.put("scoreKind","log_visit_count_or_tactical_terminal");
        result.put("evidenceAccounting","distinct_paired_paths_v1");
        result.put("minimumDistinctRootComparisons",rootNode.edges.values().stream()
            .mapToInt(e -> e.completedPaths.size()).min().orElse(0));
        result.put("minimumComparableRootRounds",rootNode.edges.values().stream()
            .mapToInt(e -> e.comparablePaths.size()).min().orElse(0));
        result.put("comparableRootActions",rootNode.edges.values().stream()
            .mapToInt(e -> e.comparablePaths.isEmpty()?0:1).sum());
        if(priorityRoot()) result.put("rootActionEvidence",rootNode.edges.values().stream().map(e ->
            EngineMain.map("action",e.action.action(),"value",e.action.value(),"status",
                !e.comparablePaths.isEmpty()?"evaluated":e.visits>0 || e.failures>0?"unfinished":"unvisited")).toList());
        int minimumRootRounds=minimumRootRounds(rootNode,samples);
        boolean balanced=balancedRootComparison(rootNode,samples,proof);
        double visitValueGap=rootVisitValueGap(rootNode,proof);
        // Fast/easy paths can finish many rounds while another root waits for
        // costs or replies. Completion visits then measure throughput, not a
        // reliable preference. Abstain instead of replacing visits with noisy
        // highest-mean labels; completed common-depth tactical fallback remains.
        boolean conflict=visitValueGap>=ROOT_VISIT_VALUE_TOLERANCE;
        boolean comparable=candidates.size()>=2 && balanced && !conflict;
        String incompleteReason=candidates.size()<2?"insufficient_complete_paired_rounds":
            !balanced?"insufficient_balanced_root_rounds":"root_visit_value_conflict";
        tieDiagnostics(rootNode,proof,balanced,result);
        result.put("rootVisitValueGap",visitValueGap);
        result.put("rootVisitValueConflict",conflict);
        result.put("candidates",candidates);result.put("supported",comparable);
        if(!comparable) result.put("reason",incompleteReason);
        result.put("rootWarmupRounds",ROOT_WARMUP_ROUNDS);
        result.put("minimumRootRounds",minimumRootRounds);
        result.put("completedSamples",comparable?samples:0);
        result.put("rootVisitSamples",samples);
        result.put("completedDepth",0);result.put("maximumSelectedDepth",maximumSelectedDepth);
        result.put("completedVisits",rootNode.edges.values().stream().mapToInt(e -> e.visits).sum());
        result.put("completedRounds",completedRounds);result.put("abortedRounds",abortedRounds);
        result.put("distinctPairedComparisons",rootNode.edges.values().stream().mapToInt(e -> e.completedPaths.size()).sum());
        result.put("reusedSelectionRounds",completedRounds-rootNode.edges.values().stream().mapToInt(e -> e.completedPaths.size()).sum());
        result.put("completedWarmupRounds",completedWarmupRounds);
        result.put("completedPreferenceRounds",completedPreferenceRounds);
        result.put("discoveryRounds",discoveryRounds);result.put("abortedDiscoveryRounds",abortedDiscoveryRounds);
        result.put("deadlineAdmissionsSkipped",deadlineAdmissionsSkipped);
        result.put("completionAwareScheduling",completionAwareScheduling);
        result.put("completionPressureCycles",completionPressureCycles);result.put("completionPriorityCycles",completionPriorityCycles);
        result.put("discoveryAccounting","separate_visit_counts_shared_value_estimates");
        result.put("discoveryScheduling","affordable_settled_preferences_adaptive_one_per_four_or_reused");
        result.put("peakPendingRootRounds",peakPendingRootRounds);
        result.put("rootWarmupWaits",rootWarmupWaits);
        result.put("cancelledPairedTasks",cancelledPairedTasks);
        result.put("stoppedIncompleteRootCoverage",stoppedIncompleteRootCoverage);
        result.put("stoppedCachedTraversal",stoppedCachedTraversal);
        result.put("stalledDiscoveryAttempts",stalledDiscoveryAttempts);
        result.put("stalledDiscoveryCompleted",stalledDiscoveryCompleted);
        result.put("redirectedCachedTraversal",redirectedCachedTraversal);
        result.put("beliefLeafBatches",beliefLeafBatches);result.put("peakBeliefLeafBatch",peakBeliefLeafBatch);
        result.put("beliefDepthCacheHits",planner.depthIndependentCacheHits);
        result.put("beliefAlphaBetaCutoffs",beliefAlphaBetaCutoffs);
        result.put("completedBeliefPlans",completedBeliefPlans);result.put("shallowBeliefPlans",shallowBeliefPlans);
        result.put("incompleteBeliefDeepenings",incompleteBeliefDeepenings);
        result.put("minimumBeliefPlanDepth",minimumBeliefPlanDepth);result.put("maximumBeliefPlanDepth",maximumBeliefPlanDepth);
        result.put("informationSets",nodes.size());result.put("cacheHits",cacheHits);
        result.put("inheritedTreeNodes",inheritedTreeNodes);
        result.put("crossDepthReplayHits",crossDepthReplayHits);
        result.put("crossDepthLeafHits",crossDepthLeafHits);
        result.put("replayWorkCacheHits",replayWorkCacheHits);
        result.put("exhaustedPaths",exhaustedPaths.size());result.put("skippedFailedPaths",skippedFailedPaths);
        result.put("exhaustedRootActions",rootNode.edges.values().stream().filter(e -> e.exhausted).count());
        result.put("opponentBeliefPlans",opponentPlans);result.put("leafBatches",leafBatches);
        result.put("policyBatches",policyBatches);result.put("policyObservations",policyObservations);
        result.put("peakPolicyBatch",peakPolicyBatch);
        result.put("peakLeafBatch",peakLeafBatch);result.put("leafBatchSize",batchSize);
        result.put("exploration",EXPLORATION);result.put("truncated",!available() || abortedRounds>0 || abortedDiscoveryRounds>0 || deadlineAdmissionsSkipped>0);
        result.put("assumptions","Paired configured-deck worlds; actor information sets; complete iterative-depth counterfactual opposing reply minimax; incomplete rounds discarded; visit counts are not independent confidence samples.");
        result.put("elapsedMs",(System.nanoTime()-started)/1000000.);
        result.put("evaluatedNodes",budget.nodes);
        result.put("discardedRollouts",new LinkedHashMap<>(budget.failures));
        var scripted=new LinkedHashMap<String,Integer>();
        budget.scriptedCompletionFailures.forEach((key,value) -> {
            int delta=value-scriptedBefore.getOrDefault(key,0);if(delta>0) scripted.put(key,delta);
        });
        result.put("scriptedCompletionFailures",scripted);
        var phases=new LinkedHashMap<String,Double>();
        budget.phaseNanos.forEach((key,value) -> phases.put(key,(value-phasesBefore.getOrDefault(key,0L))/1000000.));
        result.put("replayPhaseTimingMs",phases);
        var phaseCounts=new LinkedHashMap<String,Long>();
        budget.phaseCounts.forEach((key,value) -> phaseCounts.put(key,value-countsBefore.getOrDefault(key,0L)));
        result.put("replayPhaseCounts",phaseCounts);
        var copyCounts=new LinkedHashMap<String,Long>();var copyTimes=new LinkedHashMap<String,Double>();
        budget.legalityCopyCounts.forEach((k,v) -> copyCounts.put(k,v-copyCountsBefore.getOrDefault(k,0L)));
        budget.legalityCopyNanos.forEach((k,v) -> copyTimes.put(k,(v-copyNanosBefore.getOrDefault(k,0L))/1000000.));
        result.put("legalityCopyProfile",EngineMain.map("schemaVersion",1,"scope","depth_pass","counts",copyCounts,"workerMs",copyTimes));
        result.put("fullySpecifiedLeafVisits",rootNode.edges.values().stream().mapToInt(e -> e.fullySpecifiedLeafVisits).sum());
        result.put("scriptedLeafVisits",rootNode.edges.values().stream().mapToInt(e -> e.scriptedLeafVisits).sum());
        result.put("terminalVisits",rootNode.edges.values().stream().mapToInt(e -> e.terminalVisits).sum());
        if(!comparable && tacticalFallback.size()>=2) {
            result.put("rootVisitCandidates",candidates);
            result.put("algorithm","paired_information_set_iterative_minimax");
            result.put("fallbackFrom","ismcts");result.put("fallbackReason",incompleteReason);
            result.put("candidates",tacticalFallback);result.put("supported",true);result.remove("reason");
            result.put("completedSamples",tacticalSamples);result.put("completedDepth",tacticalDepth);
            result.put("scoreKind","tactical_minimax_fallback");
        }
    }
}
