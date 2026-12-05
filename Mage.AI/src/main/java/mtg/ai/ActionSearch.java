package mtg.ai;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.DoubleSupplier;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import mage.abilities.*;
import mage.abilities.costs.common.ExileFromGraveCost;
import mage.abilities.costs.mana.AlternateManaPaymentAbility;
import mage.abilities.costs.mana.ManaCost;
import mage.abilities.effects.mana.BasicManaEffect;
import mage.abilities.mana.*;
import mage.target.common.TargetCardInYourGraveyard;
import mage.constants.*;
import mage.game.*;
import mage.game.events.PlayerQueryEvent;
import mage.game.permanent.Permanent;
import mage.game.turn.*;
import mage.player.human.*;
import mage.players.*;

/** Bounded decision-tree replay on private copies; never resumes a live call stack. */
final class ActionSearch {
    private static final boolean FIXED_MANA_OPTIONS=!"0".equals(System.getenv("MTG_AI_SEARCH_FIXED_MANA_OPTIONS"));
    private static final boolean COMPACT_ROLLBACK_CYCLES=!"0".equals(System.getenv("MTG_AI_SEARCH_COMPACT_ROLLBACK_CYCLES"));
    private static final boolean REUSE_FINGERPRINT_WRITER=!"0".equals(System.getenv("MTG_AI_SEARCH_FINGERPRINT_WRITER"));
    interface Driver { void run(Game game); }
    record Answer(String action,Object value) implements java.io.Serializable {
        Map<String,Object> dto() { return EngineMain.map("action",action,"value",value); }
    }
    record Recorded(String signature,Answer answer,String paymentBinding) implements java.io.Serializable {
        Recorded(String signature,Answer answer) {this(signature,answer,null);}
    }
    record ObservedShuffle(UUID owner,List<UUID> cards) implements java.io.Serializable {
        ObservedShuffle {cards=List.copyOf(cards);}
    }
    record Commitment(boolean pass,boolean observed,boolean committed,boolean uncommitted,
                      boolean otherCommitted,String observerState,Map<String,String> observerSections,String unavailableReason,
                      RollbackDiagnostics.Snapshot observation,RollbackDiagnostics.Trace rollbackBoundary) {
        Commitment {observerSections=Map.copyOf(observerSections);}
        public Map<String,String> observerSections() {
            return observation==null?observerSections:observation.sections();
        }
        Commitment(boolean pass,boolean observed,boolean committed,boolean uncommitted,
                   boolean otherCommitted,String observerState,Map<String,String> observerSections,String unavailableReason) {
            this(pass,observed,committed,uncommitted,otherCommitted,observerState,observerSections,unavailableReason,null,null);
        }
        Commitment(boolean pass,boolean observed,boolean committed,boolean uncommitted,
                   boolean otherCommitted,String observerState) {
            this(pass,observed,committed,uncommitted,otherCommitted,observerState,Map.of(),"unrecorded");
        }
    }
    // PlayerView.statesSavedSize is Player.getStoredBookmark(): an undo UI
    // handle, not mana/resources or the contents of a saved game state. Native
    // replay menus do not expose undo. Ignore only the handle in progress hashes.
    static final Set<String> PROGRESS_IGNORED=Set.of("gameCycle","priorityTimeSavedTimeMs","statesSavedSize");
    private static void writeProgress(Object value,com.google.gson.stream.JsonWriter writer) throws java.io.IOException {
        if(value instanceof Map<?,?> map) {
            // Sort only the current level: do not allocate a second full DTO
            // tree and a full JSON string for every rollback fingerprint.
            writer.beginObject();
            var keys=FrozenJson.sortedStringKeys(map);
            if(keys!=null) {
                // Immutable view fragments are shared by compact/exact overlays.
                // Reuse key order, not a digest of mutable state. Non-string
                // maps retain the coercion/collision semantics below.
                boolean serializeNulls=writer.getSerializeNulls();
                for(String key:keys) if(!PROGRESS_IGNORED.contains(key)) {
                    var item=map.get(key);
                    if(item!=null || serializeNulls) {writer.name(key);writeProgress(item,writer);}
                }
            } else {
                var sorted=new TreeMap<String,Object>();
                map.forEach((key,item) -> {
                    String name=key.toString();
                    if(!PROGRESS_IGNORED.contains(name)) sorted.put(name,item);
                });
                for(var entry:sorted.entrySet()) {
                    writer.name(entry.getKey());writeProgress(entry.getValue(),writer);
                }
            }
            writer.endObject();
        } else if(value instanceof Set<?> set) {
            writer.beginArray();
            for(String item:set.stream().map(Object::toString).sorted().toList()) writer.value(item);
            writer.endArray();
        } else if(value instanceof List<?> list) {
            writer.beginArray();
            for(var item:list) writeProgress(item,writer);
            writer.endArray();
        } else if(value==null) writer.nullValue();
        else if(value instanceof String text) writer.value(text);
        else if(value instanceof Boolean flag) writer.value(flag);
        else if(value instanceof Number number) writer.value(number);
        else if(value instanceof UUID id) writer.value(id.toString());
        else IDENTITY_JSON.toJson(value,value.getClass(),writer);
    }
    static String observerState(Object view) {
        if(!REUSE_FINGERPRINT_WRITER) return legacyObserverState(view);
        var sink=ObserverDigestWriter.acquire();
        try {
            try(var writer=IDENTITY_JSON.newJsonWriter(sink)) {
                writer.setHtmlSafe(true);
                writeProgress(view,writer);
            }
            return sink.finishDigest();
        } catch(java.io.IOException impossible) {throw new IllegalStateException(impossible);}
        finally {sink.release();}
    }
    private static String legacyObserverState(Object view) {
        try {
            var digest=java.security.MessageDigest.getInstance("SHA-256");
            try(var bytes=new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(),digest);
                var text=new java.io.OutputStreamWriter(bytes,java.nio.charset.StandardCharsets.UTF_8);
                var buffered=new java.io.BufferedWriter(text);
                var writer=IDENTITY_JSON.newJsonWriter(buffered)) {
                writer.setHtmlSafe(true);
                writeProgress(view,writer);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch(java.security.NoSuchAlgorithmException | java.io.IOException impossible) {throw new IllegalStateException(impossible);}
    }
    static Map<String,String> observerViewSections(Map<?,?> view) {
        var sections=new TreeMap<String,String>();
        view.forEach((rawKey,value) -> {
            String key=rawKey.toString();
            if(PROGRESS_IGNORED.contains(key)) return;
            if(key.equals("players") && value instanceof List<?> players && players.stream().allMatch(p -> p instanceof Map)) {
                var fields=new TreeSet<String>();
                for(var player:players) ((Map<?,?>)player).keySet().forEach(field -> fields.add(field.toString()));
                sections.put("view.players.count",observerState(players.size()));
                for(String field:fields) if(!PROGRESS_IGNORED.contains(field)) {
                    var column=new ArrayList<Object>();
                    for(var player:players) {
                        var p=(Map<?,?>)player;
                        column.add(EngineMain.map("present",p.containsKey(field),"value",p.get(field)));
                    }
                    sections.put("view.players."+field,observerState(column));
                }
            } else if(key.equals("engineState") && value instanceof Map<?,?> state) {
                state.forEach((field,item) -> {
                    if(!PROGRESS_IGNORED.contains(field.toString())) sections.put("view.engineState."+field,observerState(item));
                });
            } else sections.put("view."+key,observerState(value));
        });
        return sections;
    }
    static Map<String,String> observerSections(Map<?,?> view,SearchKnowledge.Constraints known) {
        var sections=observerViewSections(view);
        sections.put("knowledge.hands",observerState(known.hands));
        sections.put("knowledge.libraries",observerState(known.libraries));
        sections.put("knowledge.top",observerState(known.top));
        return sections;
    }
    static final class Root {
        final Game snapshot,liveGame; final ReplayIdentity liveIdentity; final String kind; final Driver driver;
        final List<Recorded> prefix=new ArrayList<>();
        Map<Answer,List<Recorded>> paymentContinuations=Map.of();
        List<Recorded> selectedPaymentContinuation=List.of();
        boolean followingPaymentRoute,paymentProofRoutes;
        // Private replay transport only. Unknown future orders are still
        // determinized at the current query, never exposed as policy features.
        final List<ObservedShuffle> observedShuffles=new ArrayList<>();
        final List<String> identityPrefix=new ArrayList<>();
        final List<ReplayIdentity.Witness> identityWitnesses=new ArrayList<>();
        final Thread owner=Thread.currentThread();
        final Map<Integer,PreparedQuery> preparedQueries=new HashMap<>();
        final Map<List<Answer>,SearchMismatchDiagnostics.Query> mismatchQueries=new LinkedHashMap<>();
        int mismatchExamples;
        // Replays can be cached; Java call stacks cannot safely be resumed.
        final Map<String,Answer> ordering=new LinkedHashMap<>();
        SearchContinuation continuations=new SearchContinuation();
        // Cost-mode hints only, never outcome values or action eligibility.
        final Map<UUID,int[]> rollbackOutcomes=new HashMap<>();
        boolean deferRollback(UUID source) {
            // Cold sources should not pay eager legality before their first
            // activation has even demonstrated a cancellation. Revert to eager
            // capture for sources whose unchanged cancellations dominate.
            var counts=rollbackOutcomes.get(source);return counts==null || counts[0]>counts[1];
        }
        void rollbackOutcome(UUID source,boolean committed) {
            rollbackOutcomes.computeIfAbsent(source,key -> new int[2])[committed?0:1]++;
        }
        final Map<String,Map<Answer,Double>> policyPriors=new LinkedHashMap<>();
        // Replay transport only; never expose these private-history keys to
        // observations, information sets, or policy inputs.
        final Map<Answer,UUID> privateOccurrences=new HashMap<>();
        Object bindingStamp=new Object();
        ReplayRejections rejectedPaths;
        void bindingsChanged() {bindingStamp=new Object();}
        void rememberPrivateOccurrence(Answer answer,UUID occurrence) {
            if(!privateOccurrences.containsKey(answer)) {
                privateOccurrences.put(answer,occurrence);bindingsChanged();
            }
        }
        void rememberPrivateAbility(List<Answer> path,String occurrence) {
            if(!privateAbilityOccurrences.containsKey(path)) {
                privateAbilityOccurrences.put(path,occurrence);bindingsChanged();
            } else if(privateAbilityOccurrences.get(path)!=null
                    && !Objects.equals(privateAbilityOccurrences.get(path),occurrence)) {
                privateAbilityOccurrences.put(path,null);bindingsChanged();
            }
        }
        final Map<List<Answer>,String> privateAbilityOccurrences=new HashMap<>();
        final Map<Integer,Map<String,Answer>> liveAbilities=new HashMap<>();
        final Map<Integer,Map<String,Answer>> liveTransportAbilities=new HashMap<>();
        // Diagnostic provenance only. Never remap a missing target to a merely
        // similar token: identical-looking permanents need not be equivalent.
        final Set<UUID> generatedTargetIds=java.util.concurrent.ConcurrentHashMap.newKeySet();
        final Set<UUID> generatedAliasIds=java.util.concurrent.ConcurrentHashMap.newKeySet();
        final Map<UUID,Set<UUID>> continuationVisible=new HashMap<>();
        private final Map<UUID,CastWorldSharing.Audit> castAudits=new HashMap<>();
        CastWorldSharing.Audit castAudit(UUID observer) {
            return castAudits.computeIfAbsent(observer,id -> CastWorldSharing.audit(snapshot,id));
        }
        final Map<List<Answer>,ReplayFailureCapture.Query> auditQueries=new HashMap<>();
        boolean failureCaptured;
        Root(Game snapshot,String kind,Driver driver,ReplayIdentity identity) {
            this(snapshot,kind,driver,identity,new ReplayRejections());
        }
        private Root(Game snapshot,String kind,Driver driver,ReplayIdentity identity,ReplayRejections rejectedPaths) {
            this.snapshot=snapshot;this.liveGame=snapshot;this.kind=kind;this.driver=driver;this.liveIdentity=identity;
            this.rejectedPaths=rejectedPaths;
        }
        // Worker-local replay registries; never mutate another simulation's transport state.
        Root workerCopy() {
            var copy=new Root(snapshot,kind,driver,liveIdentity.frozenCopy(),rejectedPaths);
            copy.prefix.addAll(prefix);copy.observedShuffles.addAll(observedShuffles);
            copy.identityPrefix.addAll(identityPrefix);copy.identityWitnesses.addAll(identityWitnesses);
            copy.preparedQueries.putAll(preparedQueries);copy.mismatchQueries.putAll(mismatchQueries);
            copy.ordering.putAll(ordering);copy.policyPriors.putAll(policyPriors);
            rollbackOutcomes.forEach((key,value) -> copy.rollbackOutcomes.put(key,value.clone()));
            copy.privateOccurrences.putAll(privateOccurrences);copy.privateAbilityOccurrences.putAll(privateAbilityOccurrences);
            copy.liveAbilities.putAll(liveAbilities);copy.liveTransportAbilities.putAll(liveTransportAbilities);
            copy.generatedTargetIds.addAll(generatedTargetIds);copy.generatedAliasIds.addAll(generatedAliasIds);
            copy.continuationVisible.putAll(continuationVisible);copy.auditQueries.putAll(auditQueries);
            copy.bindingStamp=bindingStamp;
            return copy;
        }
        void mergeWorker(Root copy) {
            copy.privateOccurrences.forEach(this::rememberPrivateOccurrence);
            copy.privateAbilityOccurrences.forEach(this::rememberPrivateAbility);
            generatedTargetIds.addAll(copy.generatedTargetIds);generatedAliasIds.addAll(copy.generatedAliasIds);
            copy.auditQueries.forEach(auditQueries::putIfAbsent);
            copy.mismatchQueries.forEach((key,query) -> SearchMismatchDiagnostics.remember(this,key,query));
        }
        Root(Game g,String kind,Driver driver) {
            rejectedPaths=new ReplayRejections();
            this.snapshot=g.copy();
            if(snapshot instanceof SearchDuel duel) duel.deferSnapshotCards();
            this.liveGame=g;this.liveIdentity=new ReplayIdentity(snapshot);this.kind=kind;this.driver=driver;
            // Convert once per root. Game.copy then invokes SimPlayer.copy,
            // avoiding a second deep player copy on every replay.
            for(var entry:new ArrayList<>(snapshot.getPlayers().entrySet()))
                if(!(entry.getValue() instanceof SimPlayer))
                    snapshot.getState().getPlayers().put(entry.getKey(),new SimPlayer((PlayerImpl)entry.getValue()));
        }
    }
    private static final ThreadLocal<Root> ROOT=new ThreadLocal<>();
    private static final ThreadLocal<Run> RUN=new ThreadLocal<>();
    private static final ThreadLocal<SearchContinuation> PRIORITY_CONTINUATIONS=new ThreadLocal<>();
    static void priorityWindow(Runnable work) {
        if(!ENABLED.get() || RUN.get()!=null || PRIORITY_CONTINUATIONS.get()!=null) {work.run();return;}
        PRIORITY_CONTINUATIONS.set(new SearchContinuation());
        try {work.run();} finally {PRIORITY_CONTINUATIONS.remove();}
    }
    static final ThreadLocal<String> COPY_REASON=new ThreadLocal<>();
    static <T> T withCopyReason(String reason,Supplier<T> work) {
        String previous=COPY_REASON.get();COPY_REASON.set(reason);
        try {return work.get();}
        finally {if(previous==null) COPY_REASON.remove();else COPY_REASON.set(previous);}
    }
    static final ThreadLocal<Boolean> DEFER_LEAVES=ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<Boolean> ENABLED=ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<Boolean> CAST_FILTER = ThreadLocal.withInitial(() -> false);
    private static final boolean REUSE_PRIORITY_MENUS=!"0".equals(System.getenv("MTG_AI_SEARCH_REPLAY_PRIORITY_MENUS"));
    static void enable(boolean enabled) { ENABLED.set(enabled); }
    static void enableCastFilter(boolean enabled) { CAST_FILTER.set(enabled); }
    static <T> T within(Game g,String kind,Driver driver,Supplier<T> work) {
        if(ROOT.get()!=null || RUN.get()!=null || !(ENABLED.get() || kind.equals("priority")
                && (CAST_FILTER.get() || ReplayFailureCapture.enabled()))) return work.get();
        var root=new Root(g,kind,driver);
        var window=PRIORITY_CONTINUATIONS.get();
        if(window!=null) root.continuations=window;
        ROOT.set(root);
        try { return work.get(); }
        finally {
            ROOT.remove();
            if(window!=null && !root.prefix.isEmpty()) window.advance(root.prefix);
        }
    }
    static Root root() { return ROOT.get(); }

    static boolean alternativeCostMenu(PlayerQueryEvent event) {
        if(event.getQueryType()!=PlayerQueryEvent.QueryType.CHOOSE_CHOICE || event.getChoice()==null) return false;
        String message=event.getChoice().getMessage();
        return "Choose an alternative cost".equals(message) || "You may choose an alternative cost".equals(message);
    }

    private static String castSignature(PlayerQueryEvent event) {
        return signature(event)+(event.getChoice()==null?"":":"+event.getChoice().getMessage());
    }

    /** Filter only branches exhausted by a proven mana dead end. A truncated,
     * unrecognized or successful continuation never removes a live response. */
    static List<Answer> unpayableCasts(Game game,PlayerQueryEvent event,Collection<Answer> choices) {
        return unpayableCasts(game,event,choices,null);
    }

    static List<Answer> unpayableCasts(Game game,PlayerQueryEvent event,Collection<Answer> choices,
                                      Map<String,Integer> outcomes) {
        var live=root();var actor=event.getPlayerId();
        if(choices.isEmpty()) return List.of();
        if(live==null || !live.kind.equals("priority")) {
            countCastProbe(outcomes,"skipped_no_priority_root",choices.size());return List.of();
        }
        if(choices.size()>16) {
            countCastProbe(outcomes,"skipped_menu_limit",choices.size());return List.of();
        }
        long deadline=System.nanoTime()+75_000_000L;
        int[] remaining={32};
        var report=new CastProbeReport(false);
        var continuations=new HashMap<Answer,List<Recorded>>();
        var blocked=new ArrayList<Answer>();
        int checked=0;
        try {
            var known=SearchKnowledge.capture(game,actor,event);
            var probeRoot=live.workerCopy();
            for(var choice:choices) {
                if(System.nanoTime()>=deadline) {
                    countCastProbe(outcomes,"unchecked_deadline",choices.size()-checked);return blocked;
                }
                if(remaining[0]<=0) {
                    countCastProbe(outcomes,"unchecked_attempt_limit",choices.size()-checked);return blocked;
                }
                report.last=null;report.continuation=List.of();
                var proof=probeCast(probeRoot,actor,castSignature(event),List.of(choice),known,remaining,deadline,report,false,0);
                if(proof==CastProof.DEAD_END) blocked.add(choice);
                if(proof==CastProof.VERIFIED) rememberPaymentSuffix(continuations,choice,report.continuation);
                countCastProbe(outcomes,proof==CastProof.DEAD_END?"unpayable":report.last==null?"unknown":report.last,1);
                checked++;
            }
        } catch(Cut | RuntimeException uncertain) {
            // Leave unchecked choices available.
            if(outcomes!=null) countCastProbe(outcomes,"unchecked_"+castProbeException(uncertain),choices.size()-checked);
        }
        finally {live.paymentContinuations=Map.copyOf(continuations);live.paymentProofRoutes=false;}
        return blocked;
    }

    private static void rememberPaymentSuffix(Map<Answer,List<Recorded>> continuations,Answer choice,List<Recorded> trace) {
        if(trace.size()>1) continuations.put(choice,List.copyOf(trace.subList(1,trace.size())));
    }

    enum CastProof { VERIFIED, DEAD_END, UNKNOWN }
    record PaymentProof(List<Answer> verified,List<Answer> deadEnds,Answer planned) {
        PaymentProof(List<Answer> verified,List<Answer> deadEnds) {this(verified,deadEnds,null);}
        static final PaymentProof UNKNOWN=new PaymentProof(List.of(),List.of());
    }

    static PaymentProof paymentProof(Game game,PlayerQueryEvent event,List<Answer> choices,
                                     List<Map<String,Object>> diagnostics) {
        return paymentProof(game,event,choices,diagnostics,false);
    }

    /** Classify choices without mistaking an incomplete replay for a dead end. */
    static PaymentProof paymentProof(Game game,PlayerQueryEvent event,List<Answer> choices,
                                               List<Map<String,Object>> diagnostics,boolean allowContinuation) {
        var live=root();
        var prior=live==null?List.<Recorded>of():live.selectedPaymentContinuation;
        boolean follow=allowContinuation && live!=null && live.followingPaymentRoute && event.getQueryType()==PlayerQueryEvent.QueryType.PLAY_MANA
            && !prior.isEmpty() && prior.get(0).paymentBinding()!=null && prior.get(0).paymentBinding().equals(castPlanKey(event));
        if(live!=null) {
            live.selectedPaymentContinuation=List.of();live.followingPaymentRoute=false;
            live.paymentContinuations=Map.of();live.paymentProofRoutes=false;
        }
        String skipped=live==null || !live.kind.equals("priority")?"skipped_no_priority_root":
            choices.size()>16?"skipped_menu_limit":null;
        if(choices.isEmpty() || skipped!=null) {
            if(diagnostics!=null) {
                if(choices.isEmpty()) diagnostics.add(Map.of("outcome","skipped_empty_menu"));
                else for(var choice:choices) logPaymentRoute(diagnostics,choice,skipped,null);
            }
            return PaymentProof.UNKNOWN;
        }
        long deadline=System.nanoTime()+75_000_000L;
        int[] remaining={32};
        var verified=new ArrayList<Answer>();
        var deadEnds=new ArrayList<Answer>();
        var continuations=new HashMap<Answer,List<Recorded>>();
        var routes=choices.stream().map(choice -> new PaymentRoute(choice,diagnostics!=null)).toList();
        String unchecked=null;
        try {
            UUID actor=event.getPlayerId();
            var known=SearchKnowledge.capture(game,actor,event);
            var probeRoot=live.workerCopy();
            String signature=castSignature(event);
            var prepared=live.preparedQueries.get(live.prefix.size());
            if(!prior.isEmpty() && signature.equals(prior.get(0).signature())) {
                for(var route:routes) {
                    var stable=prepared==null?route.answer:prepared.aliases().getOrDefault(route.answer,route.answer);
                    if(!prior.get(0).answer().equals(route.answer) && !prior.get(0).answer().equals(stable)) continue;
                    if(System.nanoTime()>=deadline) break;
                    // A saved suffix is a hint, never a negative proof. Do not branch here.
                    var path=new ArrayList<Answer>();path.add(route.answer);
                    prior.stream().skip(1).map(Recorded::answer).forEach(path::add);
                    route.tried=true;
                    boolean reused=probeCast(probeRoot,actor,signature,path,known,remaining,deadline,route.report,true,1)
                        ==CastProof.VERIFIED;
                    if(reused) route.proof=CastProof.VERIFIED;
                    countCastProbe(route.report.failures,reused?"continuation_reused":"continuation_rejected",1);
                    if(reused && follow) {
                        // The selected route completed again from the live prefix.
                        // No need to probe siblings at every remaining mana click.
                        rememberPaymentSuffix(continuations,route.answer,route.report.continuation);
                        live.paymentContinuations=Map.copyOf(continuations);live.paymentProofRoutes=true;
                        if(diagnostics!=null) logPaymentRoute(diagnostics,route.answer,"verified_continuation",route.report.failures);
                        return new PaymentProof(List.of(route.answer),List.of(),route.answer);
                    }
                    break;
                }
            }
            // Give every unresolved choice a linear attempt before doing any fork expansion.
            // Revisit unresolved choices in rounds, using the same shared wall/attempt budget.
            rounds: for(int round=0;round<4;round++) {
                for(var route:routes) {
                    if(route.proof!=CastProof.UNKNOWN) continue;
                    if(System.nanoTime()>=deadline || remaining[0]<=0) {
                        unchecked=remaining[0]<=0?"unchecked_attempt_limit":"unchecked_deadline";
                        break rounds;
                    }
                    route.tried=true;
                    if(round<2) {
                        if(probeCast(probeRoot,actor,signature,List.of(route.answer),known,remaining,deadline,
                                route.report,true,round+1)==CastProof.VERIFIED) route.proof=CastProof.VERIFIED;
                    } else {
                        int allowance=Math.min(round==2?3:6,remaining[0]);
                        int[] local={allowance};
                        route.proof=probeCast(probeRoot,actor,signature,List.of(route.answer),known,local,deadline,
                            route.report,true,0);
                        remaining[0]-=allowance-Math.max(0,local[0]);
                    }
                }
            }
        } catch(Cut | RuntimeException uncertain) {
            if(diagnostics!=null) unchecked="unchecked_"+castProbeException(uncertain);
        }
        for(var route:routes) {
            if(route.proof==CastProof.VERIFIED) {
                verified.add(route.answer);
                rememberPaymentSuffix(continuations,route.answer,route.report.continuation);
            } else if(route.proof==CastProof.DEAD_END) deadEnds.add(route.answer);
            if(diagnostics!=null) logPaymentRoute(diagnostics,route.answer,switch(route.proof) {
                case VERIFIED -> "verified";
                case DEAD_END -> "dead_end";
                case UNKNOWN -> !route.tried && unchecked!=null?unchecked:"unverified";
            },route.report.failures);
        }
        live.paymentContinuations=Map.copyOf(continuations);live.paymentProofRoutes=true;
        return new PaymentProof(verified,deadEnds);
    }

    /** Only hide an answer if all its completions are dominated by known completions of another answer. */
    static List<Answer> dominatedPayments(Game game, PlayerQueryEvent event, List<Answer> verified) {
        return dominatedPayments(game,event,verified,75_000_000L);
    }

    static List<Answer> dominatedPayments(Game game, PlayerQueryEvent event, List<Answer> verified, long budgetNanos) {
        var root=root();
        var actor=event.getPlayerId();
        if(root==null || !root.kind.equals("priority") || verified.size()<2 || verified.size()>8
                || !PaymentOptions.boundedSpecialPaymentResources(game,actor)) return List.of();
        var type=event.getQueryType();
        if(type!=PlayerQueryEvent.QueryType.PLAY_MANA && (type!=PlayerQueryEvent.QueryType.CHOOSE_ABILITY
                || event.getAbilities()==null || event.getAbilities().stream().anyMatch(a ->
                    !(a instanceof ActivatedAbility mana) || !PaymentResources.ordinaryActivation(mana,game)))) return List.of();
        var branch=root.workerCopy();
        var outcomes=new LinkedHashMap<Answer,List<PaymentResources>>();
        var complete=new HashSet<Answer>();
        long deadline=System.nanoTime()+budgetNanos;
        int remaining=32;
        for(var choice:verified) {
            var rows=new ArrayList<PaymentResources>();
            // Give each root choice its own share so one large subtree cannot starve the rest.
            int[] share={remaining/(verified.size()-outcomes.size())};
            int before=share[0];
            var proof=probeCast(branch,actor,castSignature(event),List.of(choice),null,share,deadline,null,true,0,true,rows);
            remaining-=before-Math.max(0,share[0]);
            if(proof==CastProof.VERIFIED) complete.add(choice);
            outcomes.put(choice,rows);
        }
        return verified.stream().filter(choice -> complete.contains(choice) && !outcomes.get(choice).isEmpty()
            && outcomes.entrySet().stream().anyMatch(other -> !other.getKey().equals(choice)
                && outcomes.get(choice).stream().allMatch(worse -> other.getValue().stream().anyMatch(better -> better.dominates(worse)))))
            .toList();
    }

    private static final class PaymentRoute {
        final Answer answer;
        final CastProbeReport report;
        CastProof proof=CastProof.UNKNOWN;
        boolean tried;
        PaymentRoute(Answer answer,boolean diagnostics) {
            this.answer=answer;this.report=new CastProbeReport(diagnostics);
        }
    }

    static void logPaymentRoute(List<Map<String,Object>> diagnostics,Answer choice,String outcome,Map<String,Integer> failures) {
        if(diagnostics==null) return;
        String route=choice.action().equals("sendPlayerString") && "special".equals(choice.value())?"special_payment":choice.action();
        diagnostics.add(Map.of("route",route,"outcome",outcome,"branches",failures==null?Map.of():failures));
    }

    private static void countCastProbe(Map<String,Integer> outcomes,String reason,int count) {
        if(outcomes!=null && count>0) outcomes.merge(reason,count,Integer::sum);
    }

    private static String castProbeException(Throwable error) {
        if(error instanceof Cut cut) return cut.reason.equals("time_limit")
            ? (Thread.currentThread().isInterrupted()?"interrupted":"deadline") : "cut_"+cut.reason;
        return "runtime_error";
    }

    private static final class CastProbeReport {
        String last;
        List<Recorded> continuation=List.of();
        final Map<String,Integer> failures;
        CastProbeReport(boolean collectBranches) {failures=collectBranches?new LinkedHashMap<>():null;}
    }

    private static CastProof castProbeUnknown(CastProbeReport report,String value) {
        if(report!=null) {
            report.last=value;
            countCastProbe(report.failures,value,1);
        }
        return CastProof.UNKNOWN;
    }

    private static CastProof probeCast(Root root,UUID actor,String signature,List<Answer> path,
                                     SearchKnowledge.Constraints known,int[] remaining,long deadline,CastProbeReport report,
                                     boolean witness,int greedy) {
        return probeCast(root,actor,signature,path,known,remaining,deadline,report,witness,greedy,false);
    }

    private static CastProof probeCast(Root root,UUID actor,String signature,List<Answer> path,
                                     SearchKnowledge.Constraints known,int[] remaining,long deadline,CastProbeReport report,
                                     boolean witness,int greedy,boolean exact) {
        return probeCast(root,actor,signature,path,known,remaining,deadline,report,witness,greedy,exact,null);
    }

    private static CastProof probeCast(Root root,UUID actor,String signature,List<Answer> path,
                                     SearchKnowledge.Constraints known,int[] remaining,long deadline,CastProbeReport report,
                                     boolean witness,int greedy,boolean exact,List<PaymentResources> resources) {
        if(System.nanoTime()>=deadline) return castProbeUnknown(report,"deadline");
        if(remaining[0]--<=0) return castProbeUnknown(report,"attempt_limit");
        // Multi-part costs (e.g. alternative cost, targets, delve and convoke)
        // can take more than ten answers. The time and attempt caps still apply.
        if(path.size()>32) return castProbeUnknown(report,"depth_limit");
        var run=new Run(root,actor,path,deadline,0,1729,known);
        run.castProbe=signature;
        run.castGreedyWitness=greedy;
        run.castPaymentWitness=witness;
        run.exactCastProbe=exact;
        run.comparePaymentResources=resources!=null;
        run.castPaymentDiagnostics=witness && report!=null && report.failures!=null;
        RUN.set(run);
        Fork next=null;
        try {
            var game=root.snapshot.copy();run.replayGame=game;
            game.addPlayerQueryEventListener(e -> {
                if(game.getPlayer(e.getPlayerId()) instanceof SimPlayer sim) sim.event=e;
            });
            root.driver.run(game);
        } catch(CastResult result) {
            if(run.cursor<=root.prefix.size()) return castProbeUnknown(report,"result_before_answer");
            if(result.deadEnd) {
                if(witness) castProbeUnknown(report,"mana_dead_end");
                return CastProof.DEAD_END;
            }
            if(result.committed) {
                if(resources!=null) {
                    var state=PaymentResources.capture(run.replayGame,actor);
                    if(state==null) return CastProof.UNKNOWN;
                    resources.add(state);
                }
                if(!witness) castProbeUnknown(report,"payable");
                if(report!=null) report.continuation=List.copyOf(run.castPaymentTrace);
                return CastProof.VERIFIED;
            }
            return castProbeUnknown(report,"unknown_activation_failed");
        } catch(Fork fork) {
            next=fork;
        } catch(Cut | RuntimeException uncertain) {
            return report==null?CastProof.UNKNOWN:castProbeUnknown(report,castProbeException(uncertain));
        } finally {RUN.remove();}
        if(next==null) return castProbeUnknown(report,"unknown_no_result");
        boolean unknown=false, verified=false;
        for(var answer:next.choices) {
            var child=new ArrayList<>(next.trace);child.add(answer);
            CastProof result=probeCast(root,actor,signature,child,known,remaining,deadline,report,witness,greedy,exact,resources);
            if(result==CastProof.VERIFIED && resources==null) return result;
            verified|=result==CastProof.VERIFIED;
            // An unsupported branch is not evidence against its siblings.
            // Keep looking within budget but never turn a partial probe into a dead end.
            unknown|=result==CastProof.UNKNOWN;
            if(unknown && (remaining[0]<=0 || System.nanoTime()>=deadline)) return CastProof.UNKNOWN;
        }
        if(next.choices.isEmpty()) return castProbeUnknown(report,"unknown_empty_fork");
        return unknown?CastProof.UNKNOWN:verified?CastProof.VERIFIED:CastProof.DEAD_END;
    }

    private static boolean graveyardManaPayment(Ability ability) {
        return ability instanceof SpecialAction special && special.isManaAction()
            && ability.getAbilityType()==AbilityType.SPECIAL_MANA_PAYMENT
            && ability.getCosts().size()==1 && ability.getCosts().get(0) instanceof ExileFromGraveCost;
    }

    private static boolean convokePayment(Ability ability) {
        // XMage's generated special action is package-private.
        return ability instanceof SpecialAction special && special.isManaAction()
            && ability.getClass().getName().equals("mage.abilities.keyword.ConvokeSpecialAction");
    }

    private static boolean supportedSpecialPayment(Ability ability) {
        return graveyardManaPayment(ability) || convokePayment(ability)
            || ability instanceof SpecialAction special && special.isManaAction()
                && ability.getAbilityType()==AbilityType.SPECIAL_MANA_PAYMENT
                && ability.getClass().getName().equals("mage.abilities.keyword.ImproviseSpecialAction");
    }

    /** An optimistic resource bound on the engine's prepared cost, not the printed cost. */
    static boolean specialPaymentShortage(Game g,UUID actor,SpellAbility source,ManaCost unpaid) {
        return specialPaymentShortage(g,actor,source,unpaid,false);
    }

    private static boolean specialPaymentShortage(Game g,UUID actor,SpellAbility source,ManaCost unpaid,boolean canActivateMana) {
        var spell=g.getStack().getSpell(source.getSourceId());
        if(spell==null || spell.isResolving()) return false;
        var specials=spell.getAbilities(g).stream().filter(a -> a instanceof AlternateManaPaymentAbility).toList();
        if(specials.isEmpty() || specials.stream().anyMatch(a -> a.getClass()!=mage.abilities.keyword.DelveAbility.class
                && a.getClass()!=mage.abilities.keyword.ConvokeAbility.class)) return false;
        int minimum=PaymentOptions.minimumUnits(unpaid);
        if(minimum<=0) return false;
        // Other special actions, replacement effects or mana triggers could
        // generate resources while paying. Abstain rather than undercount them.
        if(g.getState().getSpecialActions().getControlledBy(actor,true).values().stream().anyMatch(a ->
                !source.getSourceId().equals(a.getSourceId()) || !(convokePayment(a)
                    || a.getClass().getName().equals("mage.abilities.keyword.DelveSpecialAction")))) return false;
        var player=g.getPlayer(actor);
        int pool=player.getManaPool().count();
        List<Permanent> convokers=specials.stream().anyMatch(a -> a instanceof mage.abilities.keyword.ConvokeAbility)?
            g.getBattlefield().getAllActivePermanents(actor).stream().filter(p -> !p.isTapped() && p.isCreature(g)).toList():List.of();
        int delve=specials.stream().anyMatch(a -> a instanceof mage.abilities.keyword.DelveAbility)?player.getGraveyard().size():0;
        var effects=g.getContinuousEffects();
        if(!PaymentOptions.boundedSpecialPaymentResources(g,actor)
                || !effects.getApplicableAsThoughEffects(mage.constants.AsThoughEffectType.SPEND_OTHER_MANA,g).isEmpty()
                || effects.getLayeredEffects(g).stream().anyMatch(e -> e.hasLayer(mage.constants.Layer.CopyEffects_1)
                    || e.hasLayer(mage.constants.Layer.ControlChangingEffects_2) || e.hasLayer(mage.constants.Layer.TypeChangingEffects_4)
                    || e.hasLayer(mage.constants.Layer.ColorChangingEffects_5) || e.hasLayer(mage.constants.Layer.AbilityAddingRemovingEffects_6)))
            return false;
        int generic=unpaid.getUnpaid().getMana().getGeneric();
        // Each creature or card contributes at most one unit, and delve only
        // pays generic costs. Uncertain mana already in the pool counts in full.
        boolean shortfall=pool+convokers.size()+delve<minimum
            || pool+convokers.size()<Math.max(0,minimum-generic)
            || convokeColorShortage(g,actor,unpaid,convokers);
        return shortfall && (!canActivateMana || PaymentOptions.onlyRejectedTapMana(g,unpaid));
    }

    private static final List<ManaType> CONVOKE_COLORS=List.of(ManaType.WHITE,ManaType.BLUE,ManaType.BLACK,ManaType.RED,ManaType.GREEN);

    private static boolean convokeColorShortage(Game game,UUID actor,ManaCost cost,List<Permanent> creatures) {
        var unpaid=cost.getUnpaid();
        var parts=unpaid instanceof mage.abilities.costs.mana.ManaCosts<?> costs?List.copyOf(costs):List.of(unpaid);
        var colored=new ArrayList<ManaCost>();
        int[] pips=new int[1<<CONVOKE_COLORS.size()];
        for(var part:parts) {
            if(part.isPaid() || !(part instanceof mage.abilities.costs.mana.ColoredManaCost
                    || part instanceof mage.abilities.costs.mana.HybridManaCost)) continue;
            int accepts=0;
            for(var option:part.getManaOptions()) {
                int color=0;
                for(int i=0;i<CONVOKE_COLORS.size();i++) if(option.get(CONVOKE_COLORS.get(i))==1) color|=1<<i;
                if(color==0 || option.count()!=1) {accepts=0;break;}
                accepts|=color;
            }
            if(accepts!=0) {pips[accepts]++;colored.add(part);}
        }
        if(colored.isEmpty()) return false;
        int pool=PaymentOptions.optimisticPoolForPips(game,actor,colored);
        int[] sources=new int[pips.length];
        for(var creature:creatures) {
            var color=creature.getColor(game);
            int mask=(color.isWhite()?1:0)|(color.isBlue()?2:0)|(color.isBlack()?4:0)|(color.isRed()?8:0)|(color.isGreen()?16:0);
            sources[mask]++;
        }
        // Each color subset must have enough distinct sources for all pips
        // confined to it. Count all potentially eligible pool units as wild.
        for(int colors=1;colors<pips.length;colors++) {
            int demand=0,supply=pool;
            for(int mask=1;mask<pips.length;mask++) {
                if((mask&~colors)==0) demand+=pips[mask];
                if((mask&colors)!=0) supply+=sources[mask];
            }
            if(demand>supply) return true;
        }
        return false;
    }

    static boolean manaCostActivation(Ability ability) {
        return ability instanceof ActivatedAbility && ability.getAbilityType()==AbilityType.ACTIVATED_NONMANA
            && !ability.getManaCosts().isEmpty();
    }

    private static boolean supportedCastPayment(ActivatedAbility ability) {
        Class<?> kind=ability.getClass();
        return ability instanceof BasicManaAbility || kind==AnyColorManaAbility.class
            || kind==ConditionalColorlessManaAbility.class || kind==ConditionalAnyColorManaAbility.class
            // SimpleManaAbility also wraps custom mana effects (including random ones).
            || kind==SimpleManaAbility.class && ability.getEffects().stream().anyMatch(e -> e.getClass()==BasicManaEffect.class)
            || supportedSpecialPayment(ability);
    }

    private static final class CastResult extends Error {
        final boolean deadEnd,committed;
        CastResult(boolean deadEnd,boolean committed) {
            super(null,null,false,false);this.deadEnd=deadEnd;this.committed=committed;
        }
    }
    static void capturePaymentFailure(PlayerQueryEvent event,String unpaid,int slot) {
        var live=root();
        if(!ReplayFailureCapture.enabled() || live==null || !live.kind.equals("priority")
                || live.failureCaptured || live.prefix.size()>=128) return;
        var run=new Run(live,event.getPlayerId(),List.of(),Long.MAX_VALUE,0,1729,null);
        run.paymentReplaySignature=castSignature(event);run.paymentReplayUnpaid=unpaid;
        run.mismatchCause="payment_dead_end";
        int previous=ReplayFailureCapture.SLOT.get();ReplayFailureCapture.SLOT.set(slot);
        try {ReplayFailureCapture.capture(run,new Budget(1,75));}
        finally {ReplayFailureCapture.SLOT.set(previous);}
    }

    private static final class PaymentReplayResult extends Error {
        final Map<String,Object> diagnostics;
        PaymentReplayResult(Map<String,Object> diagnostics) {super(null,null,false,false);this.diagnostics=diagnostics;}
    }

    static Map<String,Object> replayPaymentFailure(Root root,UUID actor,String signature,String unpaid,int millis) {
        var run=new Run(root,actor,List.of(),System.nanoTime()+millis*1_000_000L,0,1729,null);
        run.paymentReplaySignature=signature;run.paymentReplayUnpaid=unpaid;run.castPaymentWitness=true;
        RUN.set(run);
        try {
            var game=root.snapshot.copy();run.replayGame=game;
            game.addPlayerQueryEventListener(event -> {
                if(game.getPlayer(event.getPlayerId()) instanceof SimPlayer sim) sim.event=event;
            });
            root.driver.run(game);
            return Map.of("outcome","incomplete","reason","prompt_not_reached","prefixLength",root.prefix.size());
        } catch(PaymentReplayResult result) {
            RUN.remove();
            if(run.paymentFork==null) return result.diagnostics;
            var diagnostics=new LinkedHashMap<>(result.diagnostics);
            diagnostics.put("paymentOrder",comparePaymentOrder(run,run.paymentFork));
            return diagnostics;
        } catch(Cut cut) {
            return EngineMain.map("outcome","incomplete","reason",cut.reason,"mismatch",run.mismatchCause,
                "answersReplayed",run.cursor,"prefixLength",root.prefix.size());
        } finally {RUN.remove();}
    }

    private record PaymentFork(int index,int shuffles,String signature,String selected,Map<String,Answer> routes,
                               Map<String,Integer> untappedCreatureColors) {}

    private static Map<String,Object> comparePaymentOrder(Run run,PaymentFork fork) {
        var branch=run.root.workerCopy();
        branch.prefix.subList(fork.index(),branch.prefix.size()).clear();
        branch.identityPrefix.subList(fork.index(),branch.identityPrefix.size()).clear();
        branch.identityWitnesses.subList(fork.index(),branch.identityWitnesses.size()).clear();
        branch.observedShuffles.subList(fork.shuffles(),branch.observedShuffles.size()).clear();
        var routes=new LinkedHashMap<String,Object>();
        for(var kind:List.of("delve","convoke")) {
            var choice=fork.routes().get(kind);
            long now=System.nanoTime();
            long deadline=kind.equals("delve")?now+Math.max(0,run.deadline-now)/2:run.deadline;
            var report=new CastProbeReport(true);
            var proof=CastProof.UNKNOWN;
            if(choice!=null) {
                for(int greedy=1;greedy<=2 && proof!=CastProof.VERIFIED;greedy++)
                    proof=probeCast(branch,run.observer,fork.signature(),List.of(choice),null,new int[]{1},deadline,report,true,greedy,true);
                if(proof!=CastProof.VERIFIED)
                    proof=probeCast(branch,run.observer,fork.signature(),List.of(choice),null,new int[]{512},deadline,report,true,0,true);
            }
            routes.put(kind,EngineMain.map("outcome",choice==null?"not_offered":proof.name().toLowerCase(Locale.ROOT),
                "branches",report.failures));
        }
        return EngineMain.map("prefixLength",fork.index(),"recordedChoice",fork.selected(),"routes",routes,
            "untappedCreatureColors",fork.untappedCreatureColors());
    }

    static Run currentRun() { return RUN.get(); }
    static void replayMutation(Game game) {
        var run=RUN.get();
        if(run!=null && run.replayGame==game && !run.determinizing) {
            run.rejectionCacheSafe=false;run.priorityCheckpoint=null;
        }
    }
    static void replayPriorityMaintenance(Game game) {
        var run=RUN.get();
        if(run!=null && run.replayGame==game && !run.determinizing) run.rejectionCacheSafe=false;
    }
    record PreparedQuery(String signature,UUID actor,PlayerQueryEvent.QueryType kind,
                         Map<Answer,Answer> aliases,Map<Answer,ReplayIdentity.Witness> witnesses,
                         ReplayIdentity.Witness privateWitness,ReplayIdentity.Witness manaWitness) {
        PreparedQuery {aliases=Map.copyOf(aliases);witnesses=Map.copyOf(witnesses);}
        String identity(Answer answer) {
            return IDENTITY_JSON.toJson(List.of(actor,kind,aliases.getOrDefault(answer,answer).dto()));
        }
        ReplayIdentity.Witness witness(Answer answer) {
            return witnesses.getOrDefault(answer,answer.action().equals("sendPlayerManaType")?manaWitness:privateWitness);
        }
    }
    static void rememberQuery(Root root,PlayerQueryEvent event) {
        if(root==null) return;
        if(Thread.currentThread()!=root.owner) throw new IllegalStateException("Query identity must be prepared by its game owner");
        var aliases=new HashMap<Answer,Answer>();var witnesses=new HashMap<Answer,ReplayIdentity.Witness>();
        var ids=new HashSet<UUID>();var context=ReplayIdentity.queryWitness();
        var liveAbilities=new HashMap<String,Answer>();
        if(event.getAbilities()!=null) {
            abilityLineages(event,root.liveGame,root.liveIdentity).forEach((key,abilities) -> {
                if(abilities.size()==1) {
                    var actual=new Answer("sendPlayerUUID",abilities.get(0).getId().toString());
                    liveAbilities.put(key,actual);
                    aliases.put(actual,new Answer(actual.action(),UUID.nameUUIDFromBytes(key.getBytes(
                        java.nio.charset.StandardCharsets.UTF_8)).toString()));
                }
            });
            event.getAbilities().forEach(a -> ids.add(a.getId()));
        } else {
            root.liveIdentity.bindPreparedCopies(root.liveGame);
            // Include generated priority sources even when the event has no
            // explicit UUID target menu. Unknown answers keep raw identities.
            for(UUID id:root.liveIdentity.canonical.keySet()) {
                UUID stable=root.liveIdentity.object(root.liveGame,event.getPlayerId(),id);
                if(!stable.equals(id)) aliases.put(new Answer("sendPlayerUUID",id.toString()),new Answer("sendPlayerUUID",stable.toString()));
            }
        }
        if(event.getTargets()!=null) ids.addAll(event.getTargets());
        if(event.getCards()!=null) ids.addAll(event.getCards());
        if(event.getPerms()!=null) event.getPerms().forEach(p -> ids.add(p.getId()));
        if(event.getModes()!=null) ids.addAll(event.getModes().keySet());
        for(UUID id:ids) {
            var answer=new Answer("sendPlayerUUID",id.toString());
            witnesses.put(answer,ReplayIdentity.witness(root.liveGame,event,answer,Map.of(),context));
        }
        for(boolean value:List.of(false,true)) {
            var answer=new Answer("sendPlayerBoolean",value);
            witnesses.put(answer,ReplayIdentity.witness(root.liveGame,event,answer,Map.of(),context));
        }
        var mana=ReplayIdentity.witness(root.liveGame,event,new Answer("sendPlayerManaType","WHITE"),Map.of(),context);
        var prepared=new PreparedQuery(signature(event),event.getPlayerId(),event.getQueryType(),aliases,witnesses,
            new ReplayIdentity.Witness(Set.of(event.getPlayerId())),mana);
        rememberTransportAbilities(root,event);
        root.liveAbilities.put(root.prefix.size(),Map.copyOf(liveAbilities));root.bindingsChanged();
        root.preparedQueries.put(root.prefix.size(),prepared);
    }
    static void record(Root root,PlayerQueryEvent event,String action,Object value) {
        if(root!=null) {
            int index=root.prefix.size();var prepared=root.preparedQueries.get(index);
            if(prepared==null) {
                // Direct game-thread fixtures may record synchronously. Never
                // fall back to mutable live state from the dispatcher.
                rememberQuery(root,event);prepared=root.preparedQueries.get(index);
            }
            if(!prepared.signature().equals(signature(event))) throw new IllegalStateException("Prepared query identity mismatch");
            Answer answer=new Answer(action,value);String identity=prepared.identity(answer);
            var next=root.paymentContinuations.get(answer);
            boolean paymentRoute=next!=null && root.paymentProofRoutes;
            var prior=root.selectedPaymentContinuation;
            if(next==null && !prior.isEmpty() && castSignature(event).equals(prior.get(0).signature())) {
                Answer expected=prior.get(0).answer();
                if(expected.equals(answer) || expected.equals(prepared.aliases().get(answer))) {
                    next=List.copyOf(prior.subList(1,prior.size()));
                    paymentRoute=root.followingPaymentRoute;
                }
            }
            root.selectedPaymentContinuation=next==null?List.of():next;
            root.followingPaymentRoute=paymentRoute && !root.selectedPaymentContinuation.isEmpty();
            root.paymentContinuations=Map.of();root.paymentProofRoutes=false;
            var witness=prepared.witness(answer);
            root.identityPrefix.add(identity);root.identityWitnesses.add(witness);
            root.prefix.add(new Recorded(prepared.signature(),answer));root.preparedQueries.remove(index);
        }
    }
    static void createdToken(Game game,mage.game.events.GameEvent event) {
        if(event.getType()!=mage.game.events.GameEvent.EventType.CREATED_TOKEN) return;
        Run run=RUN.get();Root root=ROOT.get();
        if(run!=null) {
            run.check();
            run.identity.created(game,event,run.root.kind+":"+IDENTITY_JSON.toJson(run.identityTrace),run.identityWitnesses);
        } else if(root!=null) root.liveIdentity.created(game,event,root.kind+":"+IDENTITY_JSON.toJson(root.identityPrefix),root.identityWitnesses);
    }
    static void preparedCopy(Game game,UUID id) {
        Run run=RUN.get();Root root=ROOT.get();
        if(run==null && root==null || run!=null && (run.capturingBoundary || run.replayGame!=game)
                || run==null && root.liveGame!=game) return;
        var identity=run!=null?run.identity:root.liveIdentity;
        var trace=run!=null?run.identityTrace:root.identityPrefix;
        var witnesses=run!=null?run.identityWitnesses:root.identityWitnesses;
        identity.preparedCopy(game,id,IDENTITY_JSON.toJson(trace),witnesses);
    }
    static void delayedAbility(Game game,UUID id,Ability source) {
        Run run=RUN.get();Root root=ROOT.get();
        if(run==null && root==null || run!=null && run.capturingBoundary) return;
        var identity=run!=null?run.identity:root.liveIdentity;
        var trace=run!=null?run.identityTrace:root.identityPrefix;
        var witnesses=run!=null?run.identityWitnesses:root.identityWitnesses;
        identity.delayedAbility(game,id,source,IDENTITY_JSON.toJson(trace),witnesses);
    }
    static <T> T stackBirth(Game game,Ability ability,UUID actor,java.util.function.Supplier<T> work) {
        Run run=RUN.get();Root root=ROOT.get();
        if(run!=null && run.capturingBoundary || run==null && root==null) return work.get();
        ReplayIdentity identity=run!=null?run.identity:root.liveIdentity;
        if(!identity.stackEnabled) return work.get();
        var prefix=run!=null?run.identityTrace:root.identityPrefix;
        var witnesses=run!=null?run.identityWitnesses:root.identityWitnesses;
        var birth=identity.stack.begin(game,ability,actor,IDENTITY_JSON.toJson(prefix),witnesses);
        try {return work.get();} finally {identity.stack.end(game,birth);}
    }
    static Object stackInformation(Game game,mage.game.stack.StackObject object) {
        Run run=RUN.get();
        return run!=null && !run.identity.stackEnabled?object.getId()+":"+object.getStackAbility():ReplayStackIdentity.describe(game,object);
    }
    static Object informationIdentity(Game game,UUID actor,Object view) {
        Run run=RUN.get();return run==null?view:run.identity.view(game,actor,view);
    }
    static void tick() { if(RUN.get()!=null) RUN.get().check(); }
    static <T> T profile(String phase,Supplier<T> work) {
        Run run=RUN.get();
        if(run==null || !run.activeProfiles.add(phase)) return work.get();
        long started=System.nanoTime();
        try {return work.get();}
        finally {run.phaseNanos.merge(phase,System.nanoTime()-started,Long::sum);run.activeProfiles.remove(phase);}
    }
    static void countPhase(String name) {
        Run run=RUN.get();
        if(run!=null) run.phaseCounts.merge(name,1L,Long::sum);
    }
    static void checkPoolProbeDeadline() {
        Run run=RUN.get();
        if(run!=null && System.nanoTime()>=run.deadline) {
            countPhase("poolProbeDeadlineExpirations");throw new Cut("time_limit");
        }
    }
    static void turnEvent(Game game,mage.game.events.GameEvent event) {
        Run run=RUN.get();
        if(run!=null && run.openingSignature!=null && game==run.replayGame
                && event.getType()==mage.game.events.GameEvent.EventType.END_TURN_STEP_POST
                && run.observer.equals(event.getPlayerId()) && ++run.openingTurns==2) throw new HorizonEnd();
        if(run!=null && run.extending && event.getType()==mage.game.events.GameEvent.EventType.PLAY_TURN
                && ++run.futureTurns>1) throw new HorizonEnd();
    }
    static void observedShuffle(Game game,UUID owner) {
        Root root=ROOT.get();
        if(RUN.get()==null && root!=null && root.liveGame==game && game.getPlayer(owner)!=null)
            root.observedShuffles.add(new ObservedShuffle(owner,game.getPlayer(owner).getLibrary().getCardList()));
    }
    static boolean searchShuffle(Game game,UUID owner) {
        Run run=RUN.get();
        // Reproduce actual shuffle outcomes before the current query. A new
        // random shuffle there can change an already observed draw/menu and
        // invalidate every searched continuation before sampling even begins.
        if(run==null || !game.getPlayers().containsKey(owner)) return false;
        if(!run.sampled) {
            // Read-only legality probes may themselves clone/shuffle a game.
            // Only the driver's primary game consumes observed history.
            if(run.replayGame!=null && game!=run.replayGame) return false;
            if(run.root.observedShuffles.isEmpty()) return false; // Legacy/manual replay roots.
            if(run.prefixShuffles>=run.root.observedShuffles.size()) {
                run.mismatch="prefix:shuffle";run.mismatchCause="prefix_shuffle_unavailable";
                throw new Cut("prefix_mismatch");
            }
            var expected=run.root.observedShuffles.get(run.prefixShuffles++);
            var library=game.getPlayer(owner).getLibrary();
            if(!owner.equals(expected.owner()) || library.size()!=expected.cards().size()
                    || !new HashSet<>(library.getCardList()).equals(new HashSet<>(expected.cards()))) {
                run.mismatch="prefix:shuffle";run.mismatchCause="prefix_shuffle_mismatch";
                throw new Cut("prefix_mismatch");
            }
            library.clear();for(var id:expected.cards()) library.putOnBottom(game.getCard(id),game);
            countPhase("observedPrefixShuffles");return true;
        }
        if(run.castProbe!=null) throw new Cut("cast_probe_shuffle");
        run.continuationEligible=false; // A fresh random outcome cannot validate a saved plan.
        int slot=new ArrayList<>(game.getPlayers().keySet()).indexOf(owner);
        if(slot<0) return false;
        int count=run.shuffleCounts.merge(owner,1,Integer::sum);
        long belief=run.redetermined?7919L*(run.belief.sample()+1):0;
        SearchDuel.seededShuffle(game,owner,run.seed+belief+1000003L*slot+104729L*count);
        return true;
    }
    static final class HorizonEnd extends Error {
        HorizonEnd() {super(null,null,false,false);}
    }
    private static final com.google.gson.Gson IDENTITY_JSON=new com.google.gson.Gson();
    static List<Object> targetIdentity(Collection<? extends mage.target.Target> targets,Game game,UUID actor,ReplayIdentity identity) {
        List<Object> result=new ArrayList<>();
        for(var target:targets) result.add(Arrays.asList(target.getClass().getName(),target.getZone(),
            target.getMinNumberOfTargets(),target.getMaxNumberOfTargets(),target.getTargetName(),
            target.getTargets().stream().map(id -> List.of(identity==null?id:identity.object(game,actor,id),target.getTargetAmount(id))).toList()));
        return result;
    }
    static String selectionIdentity(Ability ability,Game game,UUID actor,ReplayIdentity identity) {
        List<Object> modes=new ArrayList<>();
        // Use printed mode order and selection counts, never regenerated mode
        // or target-instance UUIDs. Selected game objects remain meaningful.
        for(var mode:ability.getModes().values()) modes.add(List.of(
            ability.getModes().getSelectedStats(mode.getId()),targetIdentity(mode.getTargets(),game,actor,identity)));
        String cast=ability instanceof SpellAbility spell?
            spell.getSpellAbilityType()+":"+spell.getSpellAbilityCastMode():"";
        return IDENTITY_JSON.toJson(List.of(cast,ability.getModes().isPreselected(),modes,
            targetIdentity(ability.getTargets(),game,actor,identity),targetIdentity(ability.getCosts().getTargets(),game,actor,identity)));
    }
    static Map<String,List<Ability>> abilityLineages(PlayerQueryEvent event,Game game) {
        return abilityLineages(event,game,null);
    }
    static Map<String,List<Ability>> abilityLineages(PlayerQueryEvent event,Game game,ReplayIdentity replayIdentity) {
        return abilityLineages(event,game,replayIdentity,false);
    }
    static Map<String,List<Ability>> abilityLineages(PlayerQueryEvent event,Game game,ReplayIdentity replayIdentity,boolean transport) {
        Map<String,List<Ability>> result=new LinkedHashMap<>();
        if(event.getAbilities()!=null) for(Ability ability:event.getAbilities()) {
            if(supportedSpecialPayment(ability) && ability.getSourceId()!=null) {
                UUID source=replayIdentity==null?ability.getSourceId():replayIdentity.object(ability.getSourceId());
                // Engine-generated payment actions have fresh IDs. Bind the
                // exact mechanism, spell incarnation and target requirements.
                String key="special_payment:"+ability.getClass().getName()+":"+source+":"+event.getPlayerId()
                    +":"+game.getState().getZoneChangeCounter(ability.getSourceId())+":"+ability.getCosts().getText()
                    +":"+selectionIdentity(ability,game,event.getPlayerId(),replayIdentity);
                result.computeIfAbsent(key,k -> new ArrayList<>()).add(ability);
                continue;
            }
            if(ability.getOriginalId()==null || ability.getSourceId()==null) continue;
            UUID controller=ability.getControllerId();
            // Activation can assign the querying controller after menu creation.
            if(controller==null && ability instanceof ActivatedAbility) controller=event.getPlayerId();
            String intrinsic=FixedManaOptions.intrinsicLandMana(ability);
            if(intrinsic!=null) {
                var land=game.getPermanent(ability.getSourceId());
                if(land!=null && !land.isFaceDown(game) && land.isLand(game)) {
                    UUID source=replayIdentity==null?land.getId():transport?replayIdentity.object(land.getId()):
                        replayIdentity.object(game,event.getPlayerId(),land.getId());
                    String key="intrinsic_land_mana:"+source+":"+land.getZoneChangeCounter(game)+":"+controller+":"
                        +ability.getClass().getName()+":"+intrinsic;
                    result.computeIfAbsent(key,k -> new ArrayList<>()).add(ability);
                    continue;
                }
            }
            UUID original=ability.getOriginalId();
            // Some playable menus regenerate an activated ability's original
            // UUID as well as its instance UUID. Only canonicalize against a
            // unique matching ability actually registered on the source.
            // Generated payment variants can add nonmana costs; those do not
            // identify the printed lineage. Keep all actual payment costs in
            // the final key below so variants remain distinct. Multiple printed
            // matches, unknown sources and triggers still abstain.
            var source=game.getObject(ability.getSourceId());
            if(ability instanceof ActivatedAbility && source!=null && source.getAbilities().stream()
                    .noneMatch(base -> ability.getOriginalId().equals(base.getOriginalId()))) {
                var matches=source.getAbilities().stream().filter(base ->
                    base.getClass().equals(ability.getClass()) && base.getAbilityType()==ability.getAbilityType()
                    && base.getZone()==ability.getZone() && base.getRule().equals(ability.getRule())
                    && base.getManaCosts().getText().equals(ability.getManaCosts().getText())).toList();
                if(matches.size()==1 && matches.get(0).getOriginalId()!=null) original=matches.get(0).getOriginalId();
            }
            String originalKey=replayIdentity==null?original.toString():
                replayIdentity.registeredOriginal(game,event.getPlayerId(),ability,original,transport);
            if(originalKey==null) continue;
            UUID sourceKey=replayIdentity==null?ability.getSourceId():transport?
                replayIdentity.object(ability.getSourceId()):replayIdentity.object(game,event.getPlayerId(),ability.getSourceId());
            String identity=originalKey+":"+sourceKey+":"+controller
                +":"+ability.getClass().getName()+":"+ability.getAbilityType()+":"+ability.getZone()
                +":"+ability.getManaCosts().getText()+":"+ability.getManaCostsToPay().getText()
                +":"+ability.getCosts().getText()+":"+ability.getRule()+":"+selectionIdentity(ability,game,event.getPlayerId(),replayIdentity);
            result.computeIfAbsent(identity,k -> new ArrayList<>()).add(ability);
        }
        if(replayIdentity==null) return result;
        Map<String,List<Ability>> occurrences=new LinkedHashMap<>();
        for(var entry:result.entrySet()) {
            var group=entry.getValue();var keys=new LinkedHashMap<String,Ability>();boolean valid=true;
            if(transport && group.stream().allMatch(a -> a instanceof ActivatedAbility)) {
                // Full source birth + registered definition + actual costs and
                // selections, never menu order or matching rule text alone.
                occurrences.put(entry.getKey(),group);continue;
            }
            if(transport) {
                // Include event occurrence even for a singleton: a unique menu
                // alone does not establish the same trigger in another replay.
                for(var ability:group) {
                    String occurrence=replayIdentity.pendingOccurrence(game,event.getPlayerId(),ability,true);
                    if(occurrence!=null) occurrences.computeIfAbsent(entry.getKey()+":"+occurrence,k -> new ArrayList<>()).add(ability);
                }
                continue;
            }
            if(group.size()>1) for(Ability ability:group) {
                String occurrence=replayIdentity.pendingOccurrence(game,event.getPlayerId(),ability);
                if(occurrence==null || keys.putIfAbsent(entry.getKey()+":"+occurrence,ability)!=null) {valid=false;break;}
            }
            if(group.size()>1 && valid) keys.forEach((key,ability) -> occurrences.put(key,List.of(ability)));
            else occurrences.put(entry.getKey(),group);
        }
        return occurrences;
    }
    static Map<String,List<UUID>> bindingIds(Map<String,List<Ability>> lineages) {
        var frozen=new LinkedHashMap<String,List<UUID>>();
        lineages.forEach((key,abilities) -> frozen.put(key,abilities.stream().map(Ability::getId).toList()));
        return Collections.unmodifiableMap(frozen);
    }
    static String identityStep(Game game,PlayerQueryEvent event,Answer answer,Map<Answer,Answer> responses,ReplayIdentity identity) {
        return identityStep(game,event,answer,responses,identity,event.getAbilities()==null?Map.of():bindingIds(abilityLineages(event,game,identity)));
    }
    static String identityStep(Game game,PlayerQueryEvent event,Answer answer,Map<Answer,Answer> responses,ReplayIdentity identity,
                               Map<String,List<UUID>> lineages) {
        Answer actual=responses.getOrDefault(answer,answer),canonical=actual;
        if(actual.action().equals("sendPlayerUUID")) {
            if(event.getAbilities()==null) canonical=new Answer(actual.action(),
                identity.object(game,event.getPlayerId(),UUID.fromString(actual.value().toString())).toString());
            else for(var entry:lineages.entrySet())
                if(entry.getValue().size()==1 && entry.getValue().get(0).toString().equals(actual.value().toString())) {
                    canonical=new Answer(actual.action(),UUID.nameUUIDFromBytes(entry.getKey()
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());break;
                }
        }
        return IDENTITY_JSON.toJson(List.of(event.getPlayerId(),event.getQueryType(),canonical.dto()));
    }
    static String mismatchReason(Game game,PlayerQueryEvent event,Answer answer,Root root,ReplayIdentity identity) {
        return mismatchReason(game,event,answer,root,event.getAbilities()==null?Map.of():bindingIds(abilityLineages(event,game,identity)));
    }
    static String mismatchReason(Game game,PlayerQueryEvent event,Answer answer,Root root,Map<String,List<UUID>> lineages) {
        if(event.getQueryType()==PlayerQueryEvent.QueryType.PICK_TARGET && answer.action().equals("sendPlayerUUID")) {
            try {
                UUID id=UUID.fromString(answer.value().toString());
                if(root.generatedTargetIds.contains(id) && game.getPermanent(id)==null)
                    return "unavailable_generated_target";
            } catch(IllegalArgumentException invalid) { /* Preserve the ordinary mismatch diagnostic. */ }
        }
        if(event.getAbilities()==null) return "changed_followup_menu";
        if(lineages.values().stream().anyMatch(abilities -> abilities.size()>1))
            return "ambiguous_ability_lineage";
        if(lineages.values().stream().mapToInt(List::size).sum()<event.getAbilities().size())
            return "incomplete_ability_lineage";
        if(event.getAbilities().stream().anyMatch(a -> game.getObject(a.getSourceId())==null))
            return "unavailable_ability_source";
        return "changed_ability_lineage_or_menu";
    }
    static void rememberTransportAbilities(Root root,PlayerQueryEvent event) {
        var transport=new HashMap<String,Answer>();
        abilityLineages(event,root.liveGame,root.liveIdentity,true).forEach((key,abilities) -> {
            if(abilities.size()==1) transport.put(key,new Answer("sendPlayerUUID",abilities.get(0).getId().toString()));
        });
        root.liveTransportAbilities.put(root.prefix.size(),Map.copyOf(transport));root.bindingsChanged();
    }
    static void rememberAbilities(Root root,PlayerQueryEvent event) {
        rememberTransportAbilities(root,event);
        Map<String,Answer> identities=new HashMap<>();
        abilityLineages(event,root.liveGame,root.liveIdentity).forEach((key,abilities) -> {
            if(abilities.size()==1) identities.put(key,new Answer("sendPlayerUUID",abilities.get(0).getId().toString()));
        });
        root.liveAbilities.put(root.prefix.size(),identities);root.bindingsChanged();
    }
    static String signature(PlayerQueryEvent e) {
        return e.getPlayerId()+":"+e.getQueryType()+":"+e.getMessage();
    }
    // Cheap semantic binding, shared by simulated and live callbacks. Never
    // bind a resolving effect, a library selection, or an opaque ability ID.
    static boolean castPlanAbilityMenu(PlayerQueryEvent event) {
        var type=event.getQueryType();
        return event.getAbilities()!=null && (type==PlayerQueryEvent.QueryType.CHOOSE_ABILITY
            || type==PlayerQueryEvent.QueryType.PICK_ABILITY)
            && event.getAbilities().stream().allMatch(a -> a instanceof ActivatedAbility);
    }
    static String castPlanHash(String binding) {
        return UUID.nameUUIDFromBytes(binding.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }
    // Modes and announced effect targets are portable only inside the actual
    // activation call. Resolution targets never get a package binding.
    private static boolean packageOnlyPrompt(PlayerQueryEvent event) {
        return event.getQueryType()==PlayerQueryEvent.QueryType.CHOOSE_MODE || requiresLiveTarget(event);
    }
    static String castPlanKey(PlayerQueryEvent event) {
        var context=DecisionPlayer.context();
        if(context==null || context.ability()==null || !context.playerId().equals(event.getPlayerId())) return null;
        var type=event.getQueryType();
        if(type!=PlayerQueryEvent.QueryType.PLAY_MANA && type!=PlayerQueryEvent.QueryType.PICK_TARGET
                && type!=PlayerQueryEvent.QueryType.CHOOSE_CHOICE && type!=PlayerQueryEvent.QueryType.CHOOSE_MODE) return null;
        var target=context.target();
        if(type==PlayerQueryEvent.QueryType.PICK_TARGET && (target==null || target.getZone()==Zone.LIBRARY)) return null;
        boolean packageOnly=packageOnlyPrompt(event);
        if(packageOnly && (!DecisionPlayer.activating(event.getPlayerId())
                || !(context.ability() instanceof SpellAbility || context.ability().isActivatedAbility())
                || type==PlayerQueryEvent.QueryType.PICK_TARGET && !context.ability().getTargets().contains(target))) return null;
        var payment=DecisionPlayer.paymentContext(event.getPlayerId());
        if(context.ability() instanceof TriggeredAbility || type==PlayerQueryEvent.QueryType.CHOOSE_CHOICE
                && !castPlanChoice(event,context.ability(),payment!=null)) return null;
        String binding=IDENTITY_JSON.toJson(Arrays.asList(castSignature(event),context.purpose(),context.ability().getSourceId(),
            target==null?null:List.of(target.getClass().getName(),target.getMinNumberOfTargets(),
                target.getMaxNumberOfTargets(),target.getTargets()),
            payment==null?null:payment.unpaid().getUnpaid().getText(),
            event.getChoice()==null?null:event.getChoice().getKeyChoices().isEmpty()
                ?new TreeSet<>(event.getChoice().getChoices()):new TreeMap<>(event.getChoice().getKeyChoices()),
            !packageOnly?null:type==PlayerQueryEvent.QueryType.CHOOSE_MODE?new TreeMap<>(event.getModes()):Arrays.asList(
                event.isRequired(),event.getTargets()==null?null:new TreeSet<>(event.getTargets()),
                event.getCards()==null?null:new TreeSet<>(event.getCards()))));
        return (packageOnly?"package:":"")+castPlanHash(binding);
    }
    private static boolean requiresLiveTarget(PlayerQueryEvent event) {
        if(event.getQueryType()!=PlayerQueryEvent.QueryType.PICK_TARGET) return false;
        var context=DecisionPlayer.context();
        return context==null || !context.playerId().equals(event.getPlayerId()) || context.target()==null
            || context.ability()==null || context.ability().getTargets().contains(context.target());
    }
    private static boolean castPlanChoice(PlayerQueryEvent event,Ability ability,boolean paying) {
        var choice=event.getChoice();
        if(choice==null) return false;
        if(!choice.getKeyChoices().isEmpty()) return paying || alternativeCostMenu(event);
        // Unkeyed choices are only portable for an engine-identified mana
        // payment with a closed color menu, not arbitrary choice text.
        return (paying || supportedSpecialPayment(ability)) && !choice.getChoices().isEmpty()
            && choice.getChoices().stream().allMatch(value -> Set.of("WHITE","BLUE","BLACK","RED","GREEN","COLORLESS")
                .contains(value.toUpperCase(Locale.ROOT)));
    }
    private static final class VerifiedCast extends Error {
        final List<Recorded> plan;
        VerifiedCast(List<Recorded> plan) {super(null,null,false,false);this.plan=plan;}
    }
    static Answer plannedPayment(Root root,PlayerQueryEvent event,Set<UUID> sources,List<String> poolTypes) {
        if(root==null || !root.followingPaymentRoute || root.selectedPaymentContinuation.isEmpty()
                || event.getQueryType()!=PlayerQueryEvent.QueryType.PLAY_MANA) return null;
        var step=root.selectedPaymentContinuation.get(0);
        if(step.paymentBinding()==null || !step.paymentBinding().equals(castPlanKey(event))) return null;
        var answer=step.answer();
        if(answer.action().equals("sendPlayerManaType") && poolTypes.contains(answer.value())
                || answer.action().equals("sendPlayerUUID") && sources.contains(UUID.fromString(answer.value().toString()))) return answer;
        return null;
    }
    static final class Cut extends Error {
        final String reason;
        Cut() {this("incomplete");}
        Cut(String reason) {super(null,null,false,false);this.reason=reason;}
    }
    private static final class DepthLimit extends Error {
        DepthLimit() {super(null,null,false,false);}
    }
    /** Internal marker for a subtree with no admissible continuation. */
    static final class RollbackCycle extends Error {
        RollbackCycle() {super(null,null,false,false);}
    }
    static final class Fork extends Error {
        List<Answer> choices;
        final List<Answer> trace; final UUID actor; final String information; final boolean hiddenResponse;
        Map<Answer,Double> priors;
        Map<String,Object> pendingPolicy;
        SearchContinuation.Witness continuation;
        boolean packagedChoice;
        Map<Answer,Answer> tapRouteGroups=Map.of();
        final boolean reusable;
        Fork(List<Answer> choices,UUID actor,List<Answer> trace,String information,boolean hiddenResponse,Map<Answer,Double> priors) {
            this(choices,actor,trace,information,hiddenResponse,priors,false);
        }
        Fork(List<Answer> choices,UUID actor,List<Answer> trace,String information,boolean hiddenResponse,Map<Answer,Double> priors,boolean reusable) {
            super(null,null,false,false);this.choices=List.copyOf(choices);this.actor=actor;this.trace=List.copyOf(trace);
            this.reusable=reusable;
            this.information=information;this.hiddenResponse=hiddenResponse;
            this.priors=Map.copyOf(priors);
        }
    }
    static final class SimPlayer extends HumanPlayer {
        private static final long serialVersionUID=1L;
        final PlayerResponse isolated; PlayerQueryEvent event;
        Ability paying; ManaCost unpaid;
        boolean answeringQuery;
        Set<UUID> queryPaymentSources;
        Game queryPaymentGame;
        long queryGeneration;
        LegalityContext queryContext;
        void ensureQueryContext(LegalityContext context) {
            if(queryContext!=null && !queryContext.equals(context)) clearQueryCache();
            queryContext=context;
        }
        PlayableObjectsList queryPlayableObjects;
        Object queryPlayableView;
        Game queryPlayableGame;
        Game queryViewGame,queryRollbackGame,queryRollbackFrozen;
        RollbackDiagnostics.FrozenLegality queryRollbackLegality;
        final Map<UUID,RollbackDiagnostics.Snapshot> queryRollbackSnapshots=new HashMap<>();
        record ViewKey(UUID observer,boolean playability,LegalityContext context) {}
        final Map<ViewKey,Map<String,Object>> queryViews=new HashMap<>();
        record InformationKey(PlayerQueryEvent event,List<Answer> menu,DecisionPlayer.Context context,boolean policy) {}
        final Map<InformationKey,String> queryInformation=new HashMap<>();
        void viewGame(Game game) {
            ensureQueryContext(legalityContext());
            if(queryViewGame!=game) {queryViewGame=game;queryViews.clear();queryInformation.clear();}
        }
        // Read-only menu/DTO work only: replayMenu clears this after hidden-world
        // sampling, and waitForResponse clears it before any answer is executed.
        // Include all legality flags; never share mutable ability instances.
        record CostState(Class<?> type,boolean paid,String text) {}
        record LegalityContext(UUID ability,UUID source,List<CostState> costs,String mana,String unpaid,String paid,
                               List<UUID> targets,String purpose) {}
        LegalityContext legalityContext() {
            var context=DecisionPlayer.context();
            Ability ability=paying!=null?paying:context==null?null:context.ability();
            ManaCost cost=unpaid!=null?unpaid:context==null?null:context.unpaid();
            var target=context==null?null:context.target();
            return new LegalityContext(ability==null?null:ability.getId(),ability==null?null:ability.getSourceId(),
                ability==null?List.of():ability.getCosts().stream().map(c -> new CostState(c.getClass(),c.isPaid(),c.getText())).toList(),
                ability==null?null:ability.getManaCostsToPay().getText(),cost==null?null:cost.getUnpaid().getText(),
                cost==null?null:cost.getPayment().toString(),target==null?List.of():List.copyOf(target.getTargets()),
                context==null?null:context.purpose());
        }
        record PlayableKey(boolean hidden,Zone zone,boolean hideDuplicates,LegalityContext context) {}
        record ScopedPlayableKey(PlayableKey flags,Set<UUID> sources) {
            ScopedPlayableKey {sources=Set.copyOf(sources);}
        }
        Game queryLegalityGame;
        final Map<PlayableKey,List<ActivatedAbility>> queryLegality=new HashMap<>();
        final Map<ScopedPlayableKey,List<ActivatedAbility>> queryScopedLegality=new HashMap<>();
        PaymentOptions.QueryCache queryPool;
        Game legalitySourceGame,queryManaGame;
        private PriorityProbe priorityProbe;
        private static final class PriorityProbe {
            final Game original;final UUID source;Game detached;
            PriorityProbe(Game original,UUID source) {this.original=original;this.source=source;}
        }
        private static final class PriorityProven extends Error {
            PriorityProven() {super(null,null,false,false);}
        }
        private static final PriorityProven PRIORITY_PROVEN=new PriorityProven();
        boolean observedPrioritySource(Game game,UUID id) {
            if(priorityProbe!=null || game.getStep()==null || game.getStep().getStepPart()!=Step.StepPart.PRIORITY
                    || game.getState().getZone(id)!=Zone.HAND || !getHand().contains(id)) return false;
            var card=game.getCard(id);
            if(card==null || !CastWorldSharing.plainCard(card) || !id.equals(card.getMainCard().getId())) return false;
            boolean ruleModifiers=false;
            for(var effects:game.getContinuousEffects().allEffectsLists) for(var effect:effects) {
                // The normal zone scan can publish alternate-cost metadata on
                // this player. Never short-circuit those menus.
                if(effect.getEffectType()==EffectType.ASTHOUGH) return false;
                ruleModifiers|=effect.getEffectType()==EffectType.CONTINUOUS_RULE_MODIFICATION
                    || effect.getEffectType()==EffectType.COSTMODIFICATION;
            }
            if(!ruleModifiers && game.canPlaySorcery(getId()) && canPlayLand()) {
                for(var ability:card.getAbilities(game)) if(ability.getClass()==PlayLandAbility.class
                        && id.equals(ability.getSourceId()) && ability.getZone().match(Zone.HAND)
                        && ability.getCosts().isEmpty() && ability.getManaCosts().isEmpty()
                        && ((PlayLandAbility)ability).canActivate(getId(),game).canActivate()) {
                    countPhase("prefixPriorityLandCopiesAvoided");return true;
                }
            }
            priorityProbe=new PriorityProbe(game,id);
            try {
                // Preserve native ordering, including costs, replacements and
                // checks before this spell. Stop only at a positive match in
                // the native own-hand scan; negative results take the normal path.
                getPlayable(game,true,Zone.ALL,false);
                return false;
            } catch(PriorityProven found) {
                countPhase("prefixPrioritySourceProbes");return true;
            } finally {priorityProbe=null;}
        }
        mage.abilities.mana.ManaOptions queryMana;
        LegalityContext queryManaContext,queryPlayableContext;
        boolean generatingMana,legalityManaPending;
        Set<UUID> requestedPlayableSources,activePlayableSources;
        SimPlayer(PlayerImpl source) { this(source,new PlayerResponse()); }
        private SimPlayer(PlayerImpl source,PlayerResponse response) { super(source,response);isolated=response; }
        @Override public Map<UUID,ActivatedAbility> getPlayableActivatedAbilities(mage.MageObject object,Zone zone,Game game) {
            var previous=requestedPlayableSources;
            requestedPlayableSources=object==null?null:mage.util.CardUtil.getObjectParts(object);
            try {return readOnlyQuery(() -> super.getPlayableActivatedAbilities(object,zone,game));}
            finally {requestedPlayableSources=previous;}
        }
        @Override public List<ActivatedAbility> getPlayable(Game g,boolean hidden,Zone zone,boolean hideDuplicates) {
            var requested=requestedPlayableSources;var previous=activePlayableSources;
            requestedPlayableSources=null;activePlayableSources=requested;
            try {return playable(g,hidden,zone,hideDuplicates);}
            finally {activePlayableSources=previous;requestedPlayableSources=requested;}
        }
        private List<ActivatedAbility> playable(Game g,boolean hidden,Zone zone,boolean hideDuplicates) {
            countPhase("playableLegalityRequests");
            // In pinned XMage, hidden affects only own-hand enumeration;
            // duplicate elimination affects only battlefield/stack/command
            // activations. Other flag variants are exactly the same query.
            var context=answeringQuery?legalityContext():null;
            if(answeringQuery) ensureQueryContext(context);
            long generation=queryGeneration;
            // XMage copies derived alternate-casting maps back onto this player.
            // Never skip those side effects when such metadata is present.
            boolean cacheable=answeringQuery && plainPlayableQuery();
            var key=cacheable?new PlayableKey(hidden && zone.match(Zone.HAND),zone,
                hideDuplicates && (zone.match(Zone.BATTLEFIELD) || zone.match(Zone.STACK) || zone.match(Zone.COMMAND)),context):null;
            var scoped=cacheable && activePlayableSources!=null?new ScopedPlayableKey(key,activePlayableSources):null;
            if(cacheable && queryLegalityGame==g) {
                var full=queryLegality.get(key);
                if(full!=null) {
                    countPhase(scoped==null?"playableLegalityCacheHits":"sourcePlayableFromZoneCacheHits");
                    return copyPlayable(scoped==null?full:full.stream()
                        .filter(a -> scoped.sources().contains(a.getSourceId())).toList());
                }
                if(scoped!=null && queryScopedLegality.containsKey(scoped)) {
                    countPhase("sourcePlayableCacheHits");return copyPlayable(queryScopedLegality.get(scoped));
                }
            }
            countPhase(!answeringQuery?"playableMissOutsideQuery":!cacheable?"playableMissAlternateMetadata":queryLegalityGame!=g?"playableMissDifferentGame":
                scoped==null?"playableMissFlags":"playableMissSource");
            countPhase("playableLegalityCalls");
            Run run=RUN.get();
            if(run!=null && run.capturingBoundary) countPhase("diagnosticPlayableLegalityCalls");
            Game previousSource=legalitySourceGame;
            boolean previousPending=legalityManaPending;
            List<ActivatedAbility> result;
            legalitySourceGame=g;legalityManaPending=true;
            try {
                String purpose=run!=null && run.capturingBoundary?"rollback":paying!=null?"payment":
                    DecisionPlayer.context()!=null && "priority".equals(DecisionPlayer.context().purpose())?"priority":"other";
                String reason="playable:"+zone+":"+(activePlayableSources==null?"zone":"source")+":"+purpose;
                result=withCopyReason(reason,() -> profile("playableLegality",() -> profile("playableGeneration",() -> {
                    var manaOnly=manaOnlyPlayable(g,zone);
                    return manaOnly!=null?manaOnly:super.getPlayable(g,hidden,zone,hideDuplicates);
                })));
            } finally {legalitySourceGame=previousSource;legalityManaPending=previousPending;}
            if(cacheable && generation==queryGeneration && plainPlayableQuery()) {
                if(queryLegalityGame!=g) {queryLegality.clear();queryScopedLegality.clear();}
                queryLegalityGame=g;
                if(scoped==null) queryLegality.put(key,copyPlayable(result));
                else queryScopedLegality.put(scoped,copyPlayable(result));
            }
            return result;
        }
        boolean plainPlayableQuery() {
            return castSourceIdCosts.isEmpty() && castSourceIdManaCosts.isEmpty() && castSourceIdWithAlternateMana.isEmpty();
        }
        private List<ActivatedAbility> manaOnlyPlayable(Game game,Zone zone) {
            // A clicked mana-only permanent needs canActivate, not a full-zone
            // mana-production search. Keep ONE isolated game: canActivate and
            // dynamic ability callbacks are not assumed to be read-only.
            if(zone!=Zone.BATTLEFIELD || activePlayableSources==null || activePlayableSources.size()!=1
                    || game.getStep()==null || game.getStep().getStepPart()!=Step.StepPart.PRIORITY) return null;
            UUID id=activePlayableSources.iterator().next();var original=game.getPermanent(id);
            if(!activePermanent(game,original)) return null;
            var printed=original.getAbilities().stream().filter(a -> a instanceof ActivatedAbility && a.getZone().match(zone)).toList();
            if(printed.isEmpty() || printed.stream().anyMatch(a -> !(a instanceof mage.abilities.mana.ActivatedManaAbilityImpl))) return null;
            Game isolated=withCopyReason("mana_source_validation",game::createSimulationForPlayableCalc);
            var permanent=isolated.getPermanent(id);
            var abilities=permanent.getAbilities(isolated).stream()
                .filter(a -> a instanceof ActivatedAbility && a.getZone().match(zone)).toList();
            if(abilities.stream().anyMatch(a -> !(a instanceof mage.abilities.mana.ActivatedManaAbilityImpl))) {
                countPhase("manaOnlyDynamicFallbacks");return null;
            }
            countPhase("manaOnlySourceQueries");
            var result=new ArrayList<ActivatedAbility>();
            if(permanent.canUseActivatedAbilities(isolated)) for(var ability:abilities)
                if(((ActivatedAbility)ability).canActivate(getId(),isolated).canActivate() && !result.contains(ability)) result.add(((ActivatedAbility)ability).copy());
            return result;
        }
        private static List<ActivatedAbility> copyPlayable(List<ActivatedAbility> abilities) {
            var copy=new ArrayList<ActivatedAbility>(abilities.size());
            for(var ability:abilities) copy.add(ability.copy());
            return copy;
        }
        @Override protected ActivatedAbility findActivatedAbilityFromPlayable(mage.MageObject object,
                mage.abilities.mana.ManaOptions mana,Ability ability,Game game) {
            // The engine's clicked-object API enumerates a whole zone and only
            // then filters source IDs. Skip unrelated checks before cloning
            // abilities/mana, but retain global mana/effects and exact zone rules.
            if(activePlayableSources!=null && !activePlayableSources.contains(ability.getSourceId())
                    && (object==null || !activePlayableSources.contains(object.getId()))) {
                countPhase("sourceScopedLegalityChecksAvoided");return null;
            }
            // XMage copies the entire mana-option set before even dispatching
            // these cases. Neither branch consumes it. Keep the ordinary path
            // for spells, alternate casting costs and nonmana activations.
            if(ability instanceof mage.abilities.mana.ActivatedManaAbilityImpl source) {
                countPhase("playableManaCopiesAvoided");
                return source.canActivate(getId(),game).canActivate()?source:null;
            }
            if(!(ability instanceof ActivatedAbility) && !(ability instanceof mage.abilities.costs.AlternativeSourceCosts)) {
                countPhase("playableManaCopiesAvoided");return null;
            }
            ActivatedAbility found;
            if(ability instanceof ActivatedAbility activation
                    && !(ability instanceof mage.abilities.costs.AlternativeSourceCosts) && ordinaryMana(mana)) {
                // The pinned canPlay only reads ordinary mana options. The
                // dispatcher's spell-only augmentation is the sole writer;
                // isolate it only when the source has an alternate payment.
                var options=mana;
                if(!(ability instanceof SpellAbility)) {
                    countPhase("readOnlyActivationManaCopiesAvoided");
                    return canPlay(activation,mana,object,game)?activation:null;
                }
                List<mage.abilities.costs.mana.AlternateManaPaymentAbility> payments=null;
                for(var candidate:mage.util.CardUtil.getAbilities(object,game)) {
                    if(candidate instanceof mage.abilities.costs.mana.AlternateManaPaymentAbility payment) {
                        if(payments==null) payments=new ArrayList<>(1);
                        payments.add(payment);
                    }
                }
                if(payments!=null) {
                    options=mana.copy();
                    for(var payment:payments) options.addMana(payment.getManaOptions(ability,game,ability.getManaCostsToPay()));
                } else countPhase("readOnlySpellManaCopiesAvoided");
                found=canPlay(activation,options,object,game)?activation:null;
            } else found=super.findActivatedAbilityFromPlayable(object,mana,ability,game);
            var probe=priorityProbe;
            if(found!=null && probe!=null && game==probe.detached && plainPlayableQuery()
                    && (found.getClass()==SpellAbility.class || found.getClass()==PlayLandAbility.class)
                    && object instanceof mage.cards.Card && probe.source.equals(object.getId())
                    && probe.source.equals(found.getSourceId()) && game.getState().getZone(probe.source)==Zone.HAND)
                throw PRIORITY_PROVEN;
            return found;
        }
        private static boolean ordinaryMana(mage.abilities.mana.ManaOptions mana) {
            for(var option:mana) if(option.getClass()!=mage.Mana.class) return false;
            return true;
        }
        @Override public mage.abilities.mana.ManaOptions getManaAvailable(Game g) {
            // getPlayable makes a fresh isolated game before requesting mana.
            // Zone/visibility/duplicate flags do not affect that mana calculation.
            // Reuse only within the same read-only query and source game, never
            // between answers, sampled worlds or recursive mana calculations.
            boolean initial=legalitySourceGame!=null && legalityManaPending && !generatingMana;
            boolean reusable=answeringQuery && initial;
            // Only the initial mana request from getPlayable is equivalent.
            // Later ability checks may request mana for a changed simulation.
            legalityManaPending=false;
            if(initial && priorityProbe!=null && priorityProbe.detached==null && legalitySourceGame==priorityProbe.original)
                priorityProbe.detached=g;
            var currentContext=reusable?legalityContext():null;
            if(reusable) ensureQueryContext(currentContext);
            long generation=queryGeneration;
            if(reusable && queryManaGame==legalitySourceGame && queryMana!=null && currentContext.equals(queryManaContext)) {
                countPhase("playableManaCacheHits");
                return queryMana.copy();
            }
            countPhase("playableManaCalls");
            // getPlayable already detached this game. A second snapshot is
            // needed only when mana callbacks may affect the result.
            if(initial && g.inCheckPlayableState()) {
                var result=FIXED_MANA_OPTIONS?profile("playableManaGeneration",() -> FixedManaOptions.calculate(g,this)):null;
                if(result==null && !hasManaAbilities(g)) {
                    countPhase("emptyManaSimulationCopiesAvoided");
                    result=new mage.abilities.mana.ManaOptions();
                    result.addMana(getManaPool().getMana());
                    for(var mana:getManaPool().getConditionalMana()) result.addMana(mana);
                    result.removeFullyIncludedVariations();result.remove(new mage.Mana());
                    result=result.copy();
                }
                if(result!=null) {
                    if(reusable && generation==queryGeneration) {queryManaGame=legalitySourceGame;queryMana=result.copy();queryManaContext=currentContext;}
                    return result;
                }
            }
            boolean previous=generatingMana;generatingMana=true;
            try {
                String parent=COPY_REASON.get();
                var result=withCopyReason(initial?"mana_expansion:"+(parent==null?"other":parent):"mana_expansion:recursive",
                    () -> profile("playableManaGeneration",() -> super.getManaAvailable(g)));
                if(reusable && generation==queryGeneration) {queryManaGame=legalitySourceGame;queryMana=result.copy();queryManaContext=currentContext;}
                return result;
            } finally {generatingMana=previous;}
        }
        private boolean hasManaAbilities(Game game) {
            // Most positions have a land. Check it before materializing hand
            // cards from the copy-on-read snapshot just to reject this path.
            for(var permanent:game.getBattlefield().getActivePermanents(getId(),game))
                if(permanent.getAbilities(game).stream().anyMatch(a -> a instanceof mage.abilities.mana.ActivatedManaAbilityImpl
                        && a.getZone().match(Zone.BATTLEFIELD))) return true;
            for(var card:getHand().getCards(game))
                if(card.getAbilities(game).stream().anyMatch(a -> a instanceof mage.abilities.mana.ActivatedManaAbilityImpl
                        && a.getZone().match(Zone.HAND))) return true;
            return false;
        }
        @Override public PlayableObjectsList getPlayableObjects(Game g,Zone zone) {
            countPhase("playableObjectsRequests");
            if(!answeringQuery || zone!=Zone.ALL) return super.getPlayableObjects(g,zone);
            var context=legalityContext();ensureQueryContext(context);
            if(queryPlayableObjects==null || queryPlayableGame!=g || !context.equals(queryPlayableContext)) {
                long generation=queryGeneration;
                var result=super.getPlayableObjects(g,zone);
                if(generation==queryGeneration) {
                    queryPlayableObjects=result;queryPlayableGame=g;queryPlayableView=null;queryPlayableContext=context;
                }
                return result;
            }
            countPhase("playableObjectsCacheHits");return queryPlayableObjects;
        }
        Object playableView(Game game) {
            var objects=getPlayableObjects(game,Zone.ALL);
            if(!answeringQuery || queryPlayableGame!=game || queryPlayableObjects!=objects) return ViewJson.of(objects);
            if(queryPlayableView==null) queryPlayableView=profile("playableViewSerialization",() -> ViewJson.of(objects));
            else countPhase("playableViewCacheHits");
            return EngineMain.detachedView(queryPlayableView);
        }
        <T> T readOnlyQuery(Supplier<T> work) {
            if(answeringQuery) return work.get();
            answeringQuery=true;clearQueryCache();
            try {return work.get();}
            finally {answeringQuery=false;clearQueryCache();}
        }
        void clearQueryCache() {
            queryGeneration++;queryContext=null;queryPaymentGame=null;
            queryPaymentSources=null;queryPlayableObjects=null;queryPlayableGame=null;queryPlayableView=null;queryPool=null;
            queryViewGame=null;queryViews.clear();queryInformation.clear();
            queryRollbackGame=null;queryRollbackFrozen=null;queryRollbackLegality=null;queryRollbackSnapshots.clear();
            queryLegalityGame=null;queryLegality.clear();queryScopedLegality.clear();queryManaGame=null;queryMana=null;
            queryManaContext=null;queryPlayableContext=null;
        }
        @Override protected void prepareForResponse(Game g) { event=null;isolated.resetAnswers(); }
        @Override public boolean playMana(Ability a,ManaCost cost,String text,Game g) {
            Ability previous=paying;ManaCost previousCost=unpaid;paying=a;unpaid=cost;
            try {return DecisionPlayer.inContext(getId(),a,null,cost,"mana_payment",() -> super.playMana(a,cost,text,g));}
            finally {paying=previous;unpaid=previousCost;}
        }
        @Override public boolean priority(Game g) {
            return DecisionPlayer.inContext(getId(),null,null,null,"priority",() -> super.priority(g));
        }
        @Override public boolean chooseMulligan(Game g) {
            return DecisionPlayer.inContext(getId(),null,null,null,"mulligan",() -> super.chooseMulligan(g));
        }
        @Override public boolean chooseUse(Outcome o,String m,String second,String yes,String no,Ability a,Game g) {
            return DecisionPlayer.inContext(getId(),a,null,null,"optional_choice",() -> super.chooseUse(o,m,second,yes,no,a,g));
        }
        @Override public boolean choose(Outcome o,mage.target.Target t,Ability a,Game g,Map<String,java.io.Serializable> options) {
            return DecisionPlayer.inContext(getId(),a,t,null,"selection",() -> super.choose(o,t,a,g,options));
        }
        @Override public boolean chooseTarget(Outcome o,mage.target.Target t,Ability a,Game g) {
            return DecisionPlayer.inContext(getId(),a,t,null,"selection",() -> super.chooseTarget(o,t,a,g));
        }
        @Override public boolean choose(Outcome o,mage.cards.Cards c,mage.target.TargetCard t,Ability a,Game g) {
            return DecisionPlayer.inContext(getId(),a,t,null,"card_selection",() -> super.choose(o,c,t,a,g));
        }
        @Override public boolean chooseTarget(Outcome o,mage.cards.Cards c,mage.target.TargetCard t,Ability a,Game g) {
            return DecisionPlayer.inContext(getId(),a,t,null,"card_selection",() -> super.chooseTarget(o,c,t,a,g));
        }
        @Override public boolean chooseTargetAmount(Outcome o,mage.target.TargetAmount t,Ability a,Game g) {
            return DecisionPlayer.inContext(getId(),a,t,null,"target_amount",() -> super.chooseTargetAmount(o,t,a,g));
        }
        @Override public int getAmount(int min,int max,String text,Ability a,Game g) {
            return DecisionPlayer.inContext(getId(),a,null,null,"amount",() -> super.getAmount(min,max,text,a,g));
        }
        @Override public int announceX(int min,int max,String text,Game g,Ability a,boolean mana) {
            int capped = XCostLimits.maximum(getId(),min,max,g,a,mana);
            return DecisionPlayer.inContext(getId(),a,null,null,"variable_cost",() -> super.announceX(min,capped,text,g,a,mana));
        }
        @Override public Mode chooseMode(Modes modes,Ability a,Game g) {
            return DecisionPlayer.inContext(getId(),a,null,null,"mode",() -> super.chooseMode(modes,a,g));
        }
        @Override public boolean activateAbility(ActivatedAbility a,Game g) {
            replayMutation(g);
            Run run=RUN.get();
            if(run!=null && run.castProbe!=null) {
                boolean outer=run.activationDepth++==0;
                try {
                    if(outer && !(a instanceof SpellAbility) && !manaCostActivation(a)
                            || !outer && !supportedCastPayment(a)) {
                        String kind=a.getClass().getSimpleName();
                        if(kind.isEmpty()) kind=a.getClass().getName();
                        throw new Cut("cast_probe_activation_"+(outer?"initial_":"nested_")+kind);
                    }
                    if (run.comparePaymentResources && !outer && run.cursor>run.root.prefix.size()
                            && !PaymentResources.ordinaryActivation(a,g)) throw new Cut("unsupported_resource_payment");
                    boolean committed=DecisionPlayer.inContext(getId(),a,null,null,"activation",() -> super.activateAbility(a,g));
                    if(outer) throw new CastResult(false,committed); // A failed activation alone is not a proof.
                    return committed;
                } finally {run.activationDepth--;}
            }
            boolean tracked=run!=null && !run.capturingBoundary;
            boolean initial=tracked && run.initialPriority && run.initialSource!=null
                && !run.attemptObserved && run.activationDepth==0 && Objects.equals(run.initialSource,a.getSourceId())
                && (a instanceof SpellAbility || a.isActivatedAbility());
            boolean boundaryAttempt=tracked && getId().equals(run.observer) && run.rollbackSource!=null
                && !run.rollbackObserved && run.activationDepth==0 && Objects.equals(run.rollbackSource,a.getSourceId())
                && (a instanceof SpellAbility || a.isActivatedAbility());
            if(boundaryAttempt) {
                run.rollbackObserved=true;run.rollbackBefore=run.boundaryBefore(g,a.getSourceId());
            }
            if(initial) {
                run.attemptObserved=true;run.beforeAttempt=boundaryAttempt?run.rollbackBefore:run.boundaryBefore(g,a.getSourceId());run.initialAttemptOpen=true;
                run.initialAbility=a.getId();
            }
            if(tracked && run.packageAttempt!=null && run.packageSafe) {
                run.packageSafe=getId().equals(run.observer) && (initial || run.initialAttemptOpen)
                    && CastWorldSharing.activation(g,getId(),a,!initial);
                if(!run.packageSafe) {
                    countPhase("castWorldUnsupportedActivation");run.packageAttempt.released=true;
                } else if(initial) run.packageSpell=a instanceof SpellAbility;
            }
            if(tracked) run.activationDepth++;
            try {
                boolean committed=DecisionPlayer.inContext(getId(),a,null,null,"activation",() -> super.activateAbility(a,g));
                if(initial || boundaryAttempt) run.root.rollbackOutcome(a.getSourceId(),committed);
                if(initial) {
                    run.attemptCommitted=committed;run.attemptUncommitted=!committed;run.initialAttemptOpen=false;
                    if(committed && run.castPlan==null && run.initialAbilityStep!=null)
                        run.castPlan=new ArrayList<>(List.of(run.initialAbilityStep));
                    run.castPackageComplete=committed && !run.castPlanClosed && run.continuationEligible && run.castPlan!=null;
                    if(committed && (run.castWitnesses!=null || run.verifyCast)) {
                        var plan=run.castPlan==null?List.<Recorded>of():List.copyOf(run.castPlan);
                        if(run.verifyCast) throw new VerifiedCast(plan);
                        var legacy=CastPlanWitnesses.legacyPrefix(plan);
                        if(!legacy.isEmpty()) run.castWitnesses.remember(legacy,run.trace,run.seed);
                    }
                    if(!committed) run.afterAttempt=run.boundaryAfter(g,run.beforeAttempt);
                    else if(run.beforeAttempt!=null) run.beforeAttempt.discardUnused();
                } else if(tracked && committed) {
                    run.otherCommitted=true;
                    boolean mana=a instanceof mage.abilities.mana.ManaAbility;
                    if(run.initialAttemptOpen) {run.nestedSuccesses++;if(mana) run.nestedManaSuccesses++;}
                    else if(run.attemptObserved) {run.laterSuccesses++;if(mana) run.laterManaSuccesses++;}
                }
                if(boundaryAttempt && committed && run.rollbackBefore!=null) run.rollbackBefore.discardUnused();
                if(boundaryAttempt && !committed) {
                    var after=initial?run.afterAttempt:run.boundaryAfter(g,run.rollbackBefore);
                    // Rejoin the ordinary engine continuation at the restored
                    // decision, not an earlier value horizon. Only an exactly
                    // repeated no-progress state/action is a removable cycle;
                    // other targets/cost routes can still complete normally.
                    if(run.mergeUnchangedRollbacks && run.cursor>run.root.prefix.size()
                            && RollbackDiagnostics.sameState(run.rollbackBefore,after)
                            && g.getPlayers().values().stream().noneMatch(p -> p.hasWon() || p.hasLost() || p.hasDrew()))
                        run.unchangedRollback();
                }
                return committed;
            } finally {
                if(initial) run.initialAttemptOpen=false;
                if(tracked) run.activationDepth--;
            }
        }
        @Override protected boolean playAbility(ActivatedAbility ability,Game game) {
            return stackBirth(game,ability,getId(),() -> super.playAbility(ability,game));
        }
        @Override public boolean triggerAbility(TriggeredAbility ability,Game game) {
            replayMutation(game);
            return stackBirth(game,ability,getId(),() -> super.triggerAbility(ability,game));
        }
        @Override public TriggeredAbility chooseTriggeredAbility(List<TriggeredAbility> abilities,Game g) {
            return DecisionPlayer.inContext(getId(),null,null,null,"trigger_order",() -> super.chooseTriggeredAbility(abilities,g));
        }
        @Override public int chooseReplacementEffect(Map<String,String> effects,Map<String,mage.MageObject> objects,Game g) {
            return DecisionPlayer.inContext(getId(),null,null,null,"replacement_effect",() -> super.chooseReplacementEffect(effects,objects,g));
        }
        Set<UUID> paymentSources(Game g) {
            if(answeringQuery) ensureQueryContext(legalityContext());
            if(answeringQuery && queryPaymentSources!=null && queryPaymentGame==g) return queryPaymentSources;
            long generation=queryGeneration;
            Set<UUID> sources=computePaymentSources(g);
            if(answeringQuery && generation==queryGeneration) {queryPaymentSources=sources;queryPaymentGame=g;}
            return sources;
        }
        private boolean paymentSourcesAllowed(Game g) {
            if(paying==null) return false;
            if(paying.getAbilityType()==AbilityType.SPELL) {
                var spell=g.getStack().getSpell(paying.getSourceId());
                if(spell!=null && !spell.isResolving() && spell.getCurrentActivatingManaAbilitiesStep().name().equals("AFTER")) return false;
            }
            return true;
        }
        private static boolean activePermanent(Game game,Permanent permanent) {
            if(permanent==null) return false;
            // Pinned Battlefield's active list filters only phasing. Preserve
            // custom Game/Battlefield overrides rather than assuming purity.
            if(game instanceof SearchDuel && game.getBattlefield().getClass()==mage.game.permanent.Battlefield.class)
                return permanent.isPhasedIn();
            return game.getBattlefield().getAllActivePermanents().contains(permanent);
        }
        private boolean usablePaymentSource(Game g,UUID id) {
            return g.getObject(id)!=null && g.getState().getZone(id)!=null
                && !getUseableManaAbilities(g.getObject(id),g.getState().getZone(id),g).isEmpty();
        }
        boolean commonPaymentSource(Game g,UUID id) {
            if(!paymentSourcesAllowed(g)) return false;
            var permanent=g.getPermanent(id);
            boolean common=getHand().contains(id) || getGraveyard().contains(id)
                || activePermanent(g,permanent);
            return common && usablePaymentSource(g,id);
        }
        private Set<UUID> computePaymentSources(Game g) {
            if(!paymentSourcesAllowed(g)) return Set.of();
            return profile("paymentSourceEnumeration",() -> PaymentOptions.sources(g,id -> usablePaymentSource(g,id)));
        }
        @Override protected void waitForResponse(Game g) {
            if(event==null) throw new Cut("missing_query");
            Run run=RUN.get();
            Answer answer;
            // Menu construction and the policy DTO ask for the same mana
            // sources without advancing the game. Reuse only inside this query;
            // never carry playable results into another state or copied player.
            answeringQuery=true;clearQueryCache();
            try {answer=run.answer(g,event);}
            finally {answeringQuery=false;clearQueryCache();}
            answer=run.responses.getOrDefault(answer,answer);
            isolated.resetAnswers();
            switch(answer.action()) {
                case "sendPlayerBoolean": isolated.setBoolean((Boolean)answer.value());break;
                case "sendPlayerUUID": isolated.setUUID(UUID.fromString(answer.value().toString()));break;
                case "sendPlayerString": isolated.setString(answer.value().toString());break;
                case "sendPlayerInteger": isolated.setInteger(((Number)answer.value()).intValue());break;
                case "sendPlayerManaType": isolated.setManaType(ManaType.valueOf(answer.value().toString()));isolated.setResponseManaPlayerId(getId());break;
                default: throw new Cut();
            }
        }
        @Override public SimPlayer copy() { return new SimPlayer(this); }
    }
    static final class Run {
        final Root root; final UUID observer; final List<Answer> path; final ReplayIdentity identity;
        final long deadline,seed; final int depth; int cursor,queries,forcedFollow,branches;
        PackageAttempt packageAttempt;
        boolean packageSafe,packageSpell;
        CastWorldSharing.HiddenLayout packageLayout;
        ReplayPriorityMenus priorityMenus;
        CastCheckpoint priorityCheckpoint;
        int checkpointEntryQuery;
        String castProbe;
        String paymentReplaySignature,paymentReplayUnpaid;
        PaymentFork paymentFork;
        boolean castPaymentDiagnostics,castPaymentWitness,exactCastProbe;
        final List<Recorded> castPaymentTrace=new ArrayList<>();
        boolean comparePaymentResources;
        int castGreedyWitness;
        long driverStartedNanos;
        final SearchKnowledge.Constraints knowledge; boolean sampled;
        boolean extending;int futureTurns;
        String openingSignature;
        int openingTurns;
        Map<String,Deque<Integer>> openingChoices;
        boolean initialPriority,initialPass,attemptObserved,attemptCommitted,attemptUncommitted,otherCommitted;
        boolean mergeUnchangedRollbacks=true;
        UUID initialSource,initialAbility;int activationDepth;
        UUID rollbackSource;boolean rollbackObserved;
        RollbackDiagnostics.Snapshot rollbackBefore;
        int rollbackBranchStart,rollbackContinuations;
        boolean rollbackSearched;
        final Map<String,Set<UUID>> rollbackActions=new HashMap<>();
        final Map<UUID,Set<String>> rollbackCompactBySource=new HashMap<>();
        boolean initialAttemptOpen,capturingBoundary;
        int nestedSuccesses,nestedManaSuccesses,laterSuccesses,laterManaSuccesses;
        RollbackDiagnostics.Snapshot beforeAttempt,afterAttempt;
        SearchTree.Belief belief;boolean redetermined;
        final List<Answer> trace=new ArrayList<>();
        final List<Recorded> continuationPrefix=new ArrayList<>();
        Set<UUID> continuationVisible=Set.of();
        boolean continuationEligible=true;
        final ContinuationTrace.Recorder continuation=new ContinuationTrace.Recorder();
        final List<String> identityTrace=new ArrayList<>();
        final List<ReplayIdentity.Witness> identityWitnesses=new ArrayList<>();
        final Map<UUID,Integer> shuffleCounts=new HashMap<>();
        String mismatch,mismatchCause,unsupportedMenu;
        int rejectedPathIndex=-1;
        boolean rejectionCacheSafe=true,determinizing;
        void sampleWorld(Game game,UUID player,long worldSeed,SearchKnowledge.Constraints constraints) {
            boolean previous=determinizing;determinizing=true;
            try {SearchKnowledge.sample(game,player,worldSeed,constraints);}
            finally {determinizing=previous;}
        }
        Map<String,Object> prefixMismatchExample,mismatchExample;
        int prefixShuffles;
        Game replayGame;
        Set<String> mismatchDetails=Set.of();
        ReplayFailureCapture.Query auditExpected,auditActual;
        Answer auditRequested;
        List<Answer> rawReplayMenu=List.of();
        Game bindingGame;
        PlayerQueryEvent bindingEvent;
        Map<String,List<UUID>> queryLineages,queryTransportLineages;
        Map<String,List<UUID>> lineages(Game game,PlayerQueryEvent event,boolean transport) {
            if(event.getAbilities()==null) return Map.of();
            if(bindingGame!=game || bindingEvent!=event) {
                bindingGame=game;bindingEvent=event;queryLineages=null;queryTransportLineages=null;
            }
            var cached=transport?queryTransportLineages:queryLineages;
            if(cached!=null) {countPhase("abilityBindingCacheHits");return cached;}
            cached=bindingIds(abilityLineages(event,game,identity,transport));
            if(transport) queryTransportLineages=cached;else queryLineages=cached;
            countPhase("abilityBindingBuilds");return cached;
        }
        final Map<String,Long> phaseNanos=new LinkedHashMap<>(),phaseCounts=new LinkedHashMap<>();
        final Map<String,Long> legalityCopyCounts=new LinkedHashMap<>(),legalityCopyNanos=new LinkedHashMap<>();
        final Set<String> activeProfiles=new HashSet<>();
        final Map<Answer,Answer> responses=new HashMap<>();
        Run(Root root,UUID observer,List<Answer> path,long deadline,int depth,long seed,SearchKnowledge.Constraints knowledge) {
            this(root,observer,path,deadline,depth,seed,knowledge,new ReplayIdentity(root.snapshot));
        }
        Run(Root root,UUID observer,List<Answer> path,long deadline,int depth,long seed,SearchKnowledge.Constraints knowledge,
            ReplayIdentity identity) {
            this.root=root;this.observer=observer;this.path=path;this.deadline=deadline;this.depth=depth;
            this.seed=seed;this.knowledge=knowledge;this.identity=identity;
        }
        List<Recorded> castPlan;
        CastPlanWitnesses castWitnesses;
        boolean verifyCast,castPlanClosed,castPackageComplete;
        String castPlanStop;
        Recorded initialAbilityStep;
        boolean continuationAfterOpponentPass;
        void closeCastPlan(String reason) {castPlanClosed=true;if(castPlanStop==null) castPlanStop=reason;}
        Recorded castPlanAbility(Game game,PlayerQueryEvent event,Answer answer) {
            if(!castPlanAbilityMenu(event) || !answer.action().equals("sendPlayerUUID")) return null;
            Answer actual=responses.getOrDefault(answer,answer);
            for(var entry:lineages(game,event,true).entrySet()) if(entry.getValue().size()==1
                    && entry.getValue().get(0).toString().equals(actual.value())) {
                return new Recorded(castPlanHash(signature(event)),new Answer("abilityLineage",castPlanHash(entry.getKey())));
            }
            return null;
        }
        void recordContinuation(Game game,PlayerQueryEvent event,Answer answer,String mode) {
            var context=DecisionPlayer.context();
            if(!initialAttemptOpen) {
                if(initialPriority && initialSource!=null && !attemptObserved
                        && event.getPlayerId().equals(observer) && castPlanAbilityMenu(event)) {
                    initialAbilityStep=castPlanAbility(game,event,answer);
                    if(initialAbilityStep==null) closeCastPlan("unbound_ability");
                }
                return;
            }
            if(!event.getPlayerId().equals(observer) || context==null || context.ability()==null) {
                closeCastPlan("unbound_prompt");return;
            }
            Ability ability=context.ability();
            String effect=ability instanceof SpellAbility?"spell":ability.isActivatedAbility()?"activated":
                ability instanceof TriggeredAbility?"triggered":"other";
            var visible=root.continuationVisible.computeIfAbsent(observer,id -> {
                var ids=new HashSet<>(SearchKnowledge.visible(root.snapshot,id));
                ids.addAll(root.snapshot.getPlayers().keySet());
                for(var object:root.snapshot.getStack())
                    if(!(object instanceof mage.game.stack.Spell spell) || !spell.isFaceDown(root.snapshot)) ids.add(object.getId());
                return Set.copyOf(ids);
            });
            Answer response=responses.getOrDefault(answer,answer);
            if(!castPlanClosed && belief==null && !SearchModel.PROOF_ONLY.get()) {
                String key=castPlanKey(event);
                UUID responseId=response.action().equals("sendPlayerUUID")?UUID.fromString(response.value().toString()):null;
                boolean knownResponse=responseId==null || continuationVisible.contains(responseId)
                    || root.snapshot.getPlayers().containsKey(responseId)
                    || event.getQueryType()==PlayerQueryEvent.QueryType.CHOOSE_MODE && event.getModes().containsKey(responseId);
                Recorded step=key!=null?new Recorded(key,response):castPlanAbility(game,event,answer);
                if(step==null) closeCastPlan("unsupported_prompt_"+event.getQueryType());
                else if(key!=null && !knownResponse || !continuationVisible.contains(ability.getSourceId())) closeCastPlan("unbound_object");
                else if(!continuationEligible || event.getCards()!=null && !continuationVisible.containsAll(event.getCards())
                        || !continuationVisible.containsAll(SearchKnowledge.visible(game,observer))) closeCastPlan("new_information");
                else {
                    if(castPlan==null) {
                        castPlan=new ArrayList<>();
                        if(initialAbilityStep!=null) castPlan.add(initialAbilityStep);
                    }
                    castPlan.add(step);
                }
            }
            var category=ContinuationTrace.category(ability.getSourceId()!=null && visible.contains(ability.getSourceId()),effect,
                event.getQueryType().name(),response.action(),response.value(),
                event.getChoice()==null?Map.of():event.getChoice().getKeyChoices());
            continuation.add(visible,ability.getSourceId(),initialAbility!=null && Objects.equals(initialAbility,ability.getId()),effect,
                effect.equals("spell")?"casting":effect.equals("activated")?"activation":"none",
                event.getQueryType().name(),mode,response.action(),response.value(),category);
        }
        void check() { if(Thread.currentThread().isInterrupted() || ParallelSearch.simulationCancelled() || System.nanoTime()>deadline) throw new Cut("time_limit");if(queries>(openingSignature!=null?192:extending || castPaymentWitness?128:48)) throw new Cut("query_limit"); }
        private List<Answer> rawMenu(Game game,PlayerQueryEvent event) {
            var key=priorityMenus==null?null:ReplayPriorityMenus.key(this,game,event);
            int index=cursor-root.prefix.size();
            boolean continuation=priorityCheckpoint!=null && key!=null;
            if(key!=null && (continuation || index>=0 && index<path.size())) {
                var selected=index>=0 && index<path.size()?path.get(index):null;
                var cached=priorityMenus.lookup(key,game,identity,selected);
                if(cached!=null) {
                    countPhase(continuation?"continuationPriorityMenuHits":"scriptedPriorityMenuHits");
                    return cached;
                }
                countPhase(continuation?"continuationPriorityMenuMisses":"scriptedPriorityMenuMisses");
            }
            var menu=profile("menuGeneration",() -> menu(game,event));
            if(key!=null) {
                if(key.equals(ReplayPriorityMenus.key(this,game,event))) priorityMenus.remember(key,game,identity,menu);
                else priorityMenus.invalidate(key);
            }
            return menu;
        }
        List<Answer> replayMenu(Game g,PlayerQueryEvent e) {
            identity.bindPreparedCopies(g);
            responses.clear();
            // Even the same event object may be reused after a response or
            // redetermination. Cache only this one read-only query boundary.
            bindingGame=g;bindingEvent=e;queryLineages=null;queryTransportLineages=null;
            // Sampling/redetermination can change a hand before this menu.
            // Only reuse playable metadata from menu generation through its DTO.
            if(g.getPlayer(e.getPlayerId()) instanceof SimPlayer sim) sim.clearQueryCache();
            List<Answer> choices=rawMenu(g,e);
            rawReplayMenu=List.copyOf(choices);
            if(e.getQueryType()==PlayerQueryEvent.QueryType.PICK_TARGET) for(Answer answer:choices) {
                if(!answer.action().equals("sendPlayerUUID")) continue;
                UUID id=UUID.fromString(answer.value().toString());
                Permanent permanent=g.getPermanent(id);
                if(permanent!=null && permanent.isToken() && root.snapshot.getPermanent(id)==null)
                    root.generatedTargetIds.add(id);
            }
            Map<Answer,Answer> aliases=new HashMap<>();
            if(e.getAbilities()==null) for(Answer actual:choices) {
                if(!actual.action().equals("sendPlayerUUID")) continue;
                UUID id=UUID.fromString(actual.value().toString());
                if(!identity.current(g,id)) continue;
                UUID stableId=identity.object(g,e.getPlayerId(),id);
                if(stableId.equals(id)) {
                    var permanent=g.getPermanent(id);
                    UUID occurrence=identity.object(id);
                    if((identity.preparedCopy(id) || permanent!=null && permanent.isToken()) && !occurrence.equals(id))
                        root.rememberPrivateOccurrence(actual,occurrence);
                    continue;
                }
                if(cursor<=root.prefix.size()) stableId=root.liveIdentity.live(stableId);
                if(stableId==null) continue; // No observed live occurrence for root/prefix.
                Answer stable=new Answer("sendPlayerUUID",stableId.toString());
                if(stable.equals(actual) || !choices.contains(stable)) {
                    aliases.put(actual,stable);responses.put(stable,actual);
                    if(e.getQueryType()==PlayerQueryEvent.QueryType.PICK_TARGET) {
                        root.generatedTargetIds.add(stableId);
                        if(cursor>root.prefix.size()) root.generatedAliasIds.add(stableId);
                    }
                }
            }
            if(e.getAbilities()==null) return choices.stream().map(a -> aliases.getOrDefault(a,a)).toList();
            Map<String,Answer> live=root.liveAbilities.get(cursor);
            if(cursor<=root.prefix.size() && live==null) return choices;
            for(var entry:lineages(g,e,false).entrySet()) if(entry.getValue().size()==1) {
                UUID ability=entry.getValue().get(0);
                Answer actual=new Answer("sendPlayerUUID",ability.toString());
                Answer stable=cursor<=root.prefix.size()?live.get(entry.getKey()):new Answer("sendPlayerUUID",
                    UUID.nameUUIDFromBytes(entry.getKey().getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());
                // Preserve live wire responses at root/prefix, remapping only
                // uniquely identified regenerated instances inside this replay.
                if(stable!=null && choices.contains(actual) && (stable.equals(actual) || !choices.contains(stable))) {
                    aliases.put(actual,stable);responses.put(stable,actual);
                }
            }
            for(var entry:lineages(g,e,true).entrySet()) if(entry.getValue().size()==1) {
                var actual=new Answer("sendPlayerUUID",entry.getValue().get(0).toString());
                if(choices.contains(actual)) {
                    var transport=root.liveTransportAbilities.get(cursor);
                    var stable=cursor<=root.prefix.size() && transport!=null?transport.get(entry.getKey()):null;
                    if(stable!=null && !aliases.containsKey(actual) && (stable.equals(actual) || !choices.contains(stable))) {
                        aliases.put(actual,stable);responses.put(stable,actual);
                    }
                    var pathKey=privateAbilityPath(aliases.getOrDefault(actual,actual));
                    root.rememberPrivateAbility(pathKey,entry.getKey());
                }
            }
            return choices.stream().map(a -> aliases.getOrDefault(a,a)).toList();
        }
        List<Answer> privateAbilityPath(Answer answer) {
            var key=new ArrayList<>(trace);key.add(answer);return List.copyOf(key);
        }
        void rebindPrivatePath(Game game,PlayerQueryEvent event,List<Answer> menu,int index) {
            if(index>=path.size() || menu.contains(path.get(index))) return;
            Answer requested=path.get(index);
            if(event.getAbilities()!=null) {
                String occurrence=root.privateAbilityOccurrences.get(privateAbilityPath(requested));
                if(occurrence==null) return;
                var matches=lineages(game,event,true).get(occurrence);
                if(matches==null || matches.size()!=1) return;
                var actual=new Answer("sendPlayerUUID",matches.get(0).toString());
                if(menu.stream().anyMatch(candidate -> responses.getOrDefault(candidate,candidate).equals(actual)))
                    responses.put(requested,actual);
                return;
            }
            UUID occurrence=root.privateOccurrences.get(requested);
            if(occurrence==null) return;
            var matches=new ArrayList<Answer>();
            var visible=ReplayIdentity.visible(game,event.getPlayerId());
            for(var candidate:menu) if(candidate.action().equals("sendPlayerUUID")) {
                Answer actual=responses.getOrDefault(candidate,candidate);
                UUID id=UUID.fromString(actual.value().toString());
                var permanent=game.getPermanent(id);
                if((identity.preparedCopy(id) || permanent!=null && permanent.isToken()) && visible.contains(id)
                        && identity.current(game,id) && occurrence.equals(identity.object(id))) matches.add(candidate);
            }
            // Same full creation history, not matching appearance. Keep the
            // legal menu/information unchanged; alias only the recorded path.
            if(matches.size()==1) {
                Answer candidate=matches.get(0);
                responses.put(requested,responses.getOrDefault(candidate,candidate));
            }
        }
        Set<String> pathMismatchDetails(Game g,PlayerQueryEvent e,Answer answer,List<Answer> offered) {
            var details=new TreeSet<String>();
            // Structural categories only: never record identities, hidden menu
            // contents, messages or ability text from a sampled world.
            details.add("menu:"+(offered.isEmpty()?"empty":offered.size()==1?"forced":"choice"));
            details.add("answer_action:"+(offered.stream().anyMatch(a -> a.action().equals(answer.action()))?"offered":"absent"));
            Answer actual=responses.getOrDefault(answer,answer);
            details.add("response:"+(responses.containsKey(answer)?"aliased":"unmapped"));
            details.add("raw_response:"+(rawReplayMenu.contains(actual)?"offered":"absent"));
            if(answer.action().equals("sendPlayerUUID") && e.getAbilities()==null) {
                try {
                    UUID reference=UUID.fromString(answer.value().toString());
                    boolean alias=root.generatedAliasIds.contains(reference);
                    boolean liveWire=!alias && root.liveIdentity.generated(reference);
                    UUID canonical=liveWire?root.liveIdentity.object(reference):reference;
                    if(!alias && !liveWire && !root.generatedTargetIds.contains(reference)) {
                        // Ordinary SELECT menus also contain hand cards and
                        // players, not just the permanents tracked by lineage.
                        details.add("reference:native");details.add("binding:resolved");
                        details.add("object:"+(g.getObject(reference)!=null || g.getPlayers().containsKey(reference)?"present":"absent"));
                    } else {
                        var referenceDetails=identity.referenceDiagnostics(g,e.getPlayerId(),canonical,alias || liveWire);
                        if(liveWire) {referenceDetails.remove("reference:canonical");referenceDetails.add("reference:live_wire");}
                        details.addAll(referenceDetails);
                    }
                } catch(IllegalArgumentException invalid) {details.add("reference:invalid_uuid");}
            }
            if(e.getAbilities()!=null) {
                var lineages=lineages(g,e,false);
                details.add("ability_binding:"+(lineages.values().stream().anyMatch(a -> a.size()>1)?"ambiguous":
                    lineages.values().stream().mapToInt(List::size).sum()<e.getAbilities().size()?"incomplete":"unique"));
            }
            return details;
        }
        Set<String> generatedReferenceDetails(Game g,PlayerQueryEvent e,UUID reference) {
            boolean alias=root.generatedAliasIds.contains(reference);
            boolean liveWire=!alias && root.liveIdentity.generated(reference);
            UUID canonical=liveWire?root.liveIdentity.object(reference):reference;
            var details=identity.referenceDiagnostics(g,e.getPlayerId(),canonical,alias || liveWire);
            if(liveWire) {details.remove("reference:canonical");details.add("reference:live_wire");}
            UUID actual=alias || liveWire?identity.live(canonical):reference;
            if(actual!=null) details.add("offered:"+(e.getTargets()!=null && e.getTargets().contains(actual)?"yes":"no"));
            return details;
        }
        boolean knownPrefixAnswer(Game g,PlayerQueryEvent e,Answer answer) {
            if(e.getAbilities()!=null) return false; // Preserve regenerated ability alias validation.
            if(e.getQueryType()==PlayerQueryEvent.QueryType.SELECT) {
                if(answer.action().equals("sendPlayerBoolean")) return Boolean.FALSE.equals(answer.value());
                if(!answer.action().equals("sendPlayerUUID") || ReplayFailureCapture.enabled() || SearchModel.PROOF_ONLY.get()
                        || !ReplayPriorityMenus.standardPriority(g,e)) return false;
                UUID id;
                try {id=UUID.fromString(answer.value().toString());}
                catch(IllegalArgumentException invalid) {return false;}
                if(identity.generated(id) || root.generatedAliasIds.contains(id) || root.liveIdentity.generated(id)) return false;
                return ((SimPlayer)g.getPlayer(e.getPlayerId())).observedPrioritySource(g,id);
            }
            if(e.getQueryType()==PlayerQueryEvent.QueryType.CHOOSE_CHOICE && e.getChoice()!=null) {
                var choice=e.getChoice();
                if(answer.action().equals("sendPlayerBoolean"))
                    return Boolean.FALSE.equals(answer.value()) && !choice.isRequired();
                var keys=choice.getKeyChoices().isEmpty()?choice.getChoices():choice.getKeyChoices().keySet();
                boolean valid=answer.action().equals("sendPlayerString") && keys.contains(answer.value());
                if(valid) countPhase("prefixChoiceFastPaths");
                return valid;
            }
            if(e.getQueryType()!=PlayerQueryEvent.QueryType.PLAY_MANA) return false;
            if(answer.action().equals("sendPlayerBoolean")) return Boolean.FALSE.equals(answer.value()) && !e.isRequired();
            if(answer.action().equals("sendPlayerManaType") && g.getPlayer(e.getPlayerId()) instanceof SimPlayer sim
                    && sim.paying!=null && sim.unpaid!=null) {
                boolean valid=PaymentOptions.poolTypeProgress(g,e.getPlayerId(),sim.paying,sim.unpaid,answer.value().toString());
                if(valid) countPhase("prefixPoolPaymentFastPaths");
                return valid;
            }
            if(answer.action().equals("sendPlayerUUID") && g.getPlayer(e.getPlayerId()) instanceof SimPlayer sim) {
                UUID id;
                try {id=UUID.fromString(answer.value().toString());}
                catch(IllegalArgumentException invalid) {return false;}
                return sim.commonPaymentSource(g,id);
            }
            return false;
        }
        void unchangedRollback() {
            // The source's other target/cost branches are siblings of this
            // cancellation. Do not recurse into the same source again at the
            // identical state: those completions are already represented.
            // Observed prefixes are not searched alternatives, so a cancellation
            // from a fixed historical start must allow one fresh full attempt.
            if(rollbackSearched) {
                rollbackActions.computeIfAbsent(rollbackBefore.state(),key -> new HashSet<>()).add(rollbackSource);
                rollbackCompactBySource.computeIfAbsent(rollbackSource,key -> new HashSet<>())
                    .add(COMPACT_ROLLBACK_CYCLES?rollbackBefore.compact():null);
            }
            rollbackContinuations++;
            // A same-state transition consumes query/time budget, not strategic
            // depth. Real followups do.
            branches=rollbackBranchStart;
        }
        boolean rememberPriorityChoice(PlayerQueryEvent e,Answer answer) {
            var context=DecisionPlayer.context();
            if(!root.kind.equals("priority") || activationDepth!=0
                    || e.getQueryType()!=PlayerQueryEvent.QueryType.SELECT || e.getAbilities()!=null
                    || !e.getPlayerId().equals(observer) || context==null || !context.purpose().equals("priority")) return false;
            rollbackSource=answer.action().equals("sendPlayerUUID")?
                UUID.fromString(responses.getOrDefault(answer,answer).value().toString()):null;
            rollbackObserved=false;rollbackBefore=null;
            rollbackSearched=false;rollbackBranchStart=branches;
            return true;
        }
        void initialChoice(PlayerQueryEvent e,int index,Answer answer,int branch) {
            if(rememberPriorityChoice(e,answer)) {rollbackBranchStart=branch;rollbackSearched=true;}
            var context=DecisionPlayer.context();
            if(index!=0 || !root.kind.equals("priority")
                    || e.getQueryType()!=PlayerQueryEvent.QueryType.SELECT || e.getAbilities()!=null
                    || !e.getPlayerId().equals(observer) || context==null || !context.purpose().equals("priority")) return;
            if(answer.action().equals("sendPlayerBoolean") && Boolean.FALSE.equals(answer.value())) {
                initialPriority=true;initialPass=true;
            } else if(answer.action().equals("sendPlayerUUID")) {
                initialPriority=true;initialSource=UUID.fromString(responses.getOrDefault(answer,answer).value().toString());
            }
        }
        Set<String> rollbackCycleCandidates(List<Answer> menu) {
            var candidates=new HashSet<String>();
            for(var answer:menu) if(answer.action().equals("sendPlayerUUID")) {
                UUID source=UUID.fromString(responses.getOrDefault(answer,answer).value().toString());
                candidates.addAll(rollbackCompactBySource.getOrDefault(source,Set.of()));
            }
            return candidates;
        }
        RollbackDiagnostics.Snapshot boundaryCycle(Game game,Set<String> candidates) {
            return boundarySnapshot(game,candidates,false);
        }
        RollbackDiagnostics.Snapshot boundaryAfter(Game game,RollbackDiagnostics.Snapshot before) {
            if(System.nanoTime()>deadline) return RollbackDiagnostics.unavailable("deadline");
            boolean previous=capturingBoundary;capturingBoundary=true;
            try {
                return profile("rollbackBoundary",() -> RollbackDiagnostics.captureAfter(game,observer,before));
            } catch(Cut cut) {return RollbackDiagnostics.unavailable("snapshot_cut:"+cut.reason);}
            catch(RuntimeException failure) {return RollbackDiagnostics.unavailable("snapshot_error:"+failure.getClass().getSimpleName());}
            finally {capturingBoundary=previous;}
        }
        RollbackDiagnostics.Snapshot boundaryBefore(Game game,UUID source) {
            // Unknown/successful sources defer legality; repeated unchanged
            // cancellations retain eager capture to avoid needless frozen copies.
            return boundarySnapshot(game,null,root.deferRollback(source));
        }
        private RollbackDiagnostics.Snapshot boundarySnapshot(Game game,Set<String> cycleCandidates,boolean deferred) {
            if(System.nanoTime()>deadline) return RollbackDiagnostics.unavailable("deadline");
            boolean previous=capturingBoundary;capturingBoundary=true;
            try {
                return profile("rollbackBoundary",() -> cycleCandidates!=null
                    ?cycleCandidates.contains(null)?RollbackDiagnostics.captureIdentity(game,observer):
                        RollbackDiagnostics.captureCycleIdentity(game,observer,cycleCandidates)
                    :deferred?RollbackDiagnostics.captureBefore(game,observer):RollbackDiagnostics.capture(game,observer));
            } catch(Cut cut) {return RollbackDiagnostics.unavailable("snapshot_cut:"+cut.reason);}
            catch(RuntimeException failure) {return RollbackDiagnostics.unavailable("snapshot_error:"+failure.getClass().getSimpleName());}
            finally {capturingBoundary=previous;}
        }
        Commitment commitment(Game game,SearchTree.Leaf leaf) {
            if(!initialPriority) return null;
            String state=null,unavailable="not_required";
            Map<String,String> sections=Map.of();
            RollbackDiagnostics.Snapshot observation=null;
            // Reuse the player-filtered view and observer-known card partitions,
            // including top order: equal boards must not erase gained knowledge.
            // Portable leaves without a view provide no equivalence evidence.
            // A failed activation alone does not prove that costs were refunded.
            if(initialPass || attemptUncommitted && !otherCommitted) {
                unavailable="value_view_unavailable";
                if(leaf.observation!=null && leaf.observation.get("game") instanceof Map<?,?> view) try {
                    var known=SearchKnowledge.capture(game,observer,null);
                    observation=RollbackDiagnostics.snapshot(view,known);
                    state=observation.state();unavailable="none";
                } catch(Cut unavailableKnowledge) {
                    unavailable="observer_knowledge:"+unavailableKnowledge.reason;
                }
            }
            var boundary=attemptObserved?new RollbackDiagnostics.Trace(beforeAttempt,afterAttempt,
                nestedSuccesses,nestedManaSuccesses,laterSuccesses,laterManaSuccesses):null;
            return new Commitment(initialPass,attemptObserved,attemptCommitted,attemptUncommitted,otherCommitted,state,sections,unavailable,
                observation,boundary);
        }
        Cut prefixMismatch(PlayerQueryEvent event,Recorded expected,int index,String reason,List<Answer> menu) {
            mismatch="prefix:"+root.kind+":"+event.getQueryType()+":"+index+":"+expected.answer().action();
            mismatchCause=reason;
            String[] signature=expected.signature().split(":",3);
            prefixMismatchExample=EngineMain.map("schemaVersion",1,"index",index,"prefixLength",root.prefix.size(),
                "reason",reason,"expectedType",signature.length>1?signature[1]:"unknown",
                "actualType",event.getQueryType().name(),"actorMatches",expected.signature().startsWith(event.getPlayerId()+":"),
                "action",expected.answer().action(),"menuSize",menu==null?-1:menu.size());
            prefixMismatchExample.put("firstDivergentQuery",index);
            var expectedBindings=root.liveAbilities.get(index);
            var expectedTransport=root.liveTransportAbilities.get(index);
            String binding=expectedBindings==null?null:expectedBindings.entrySet().stream()
                .filter(entry -> entry.getValue().equals(expected.answer())).map(Map.Entry::getKey).findFirst().orElse(null);
            String transport=expectedTransport==null?null:expectedTransport.entrySet().stream()
                .filter(entry -> entry.getValue().equals(expected.answer())).map(Map.Entry::getKey).findFirst().orElse(null);
            prefixMismatchExample.put("requestedLineageAvailable",binding!=null);
            prefixMismatchExample.put("requestedTransportAvailable",transport!=null);
            // Only compare bindings already built for this actual menu. A
            // signature failure must not generate a query for diagnostics.
            prefixMismatchExample.put("actualBindingsAvailable",menu!=null && queryLineages!=null);
            if(menu!=null && queryLineages!=null) {
                prefixMismatchExample.put("matchingRequestedLineages",binding==null?0:queryLineages.getOrDefault(binding,List.of()).size());
                prefixMismatchExample.put("matchingRequestedTransport",transport==null || queryTransportLineages==null?0:
                    queryTransportLineages.getOrDefault(transport,List.of()).size());
            }
            ReplayFailureCapture.observePrefix(this,event,expected,menu,index);
            return new Cut("prefix_mismatch");
        }
        private Answer castProbeAnswer(Game g,PlayerQueryEvent e) {
            if(!observer.equals(e.getPlayerId())) throw new Cut("cast_probe_other_actor");
            int index=cursor-root.prefix.size();
            if(index==0 && !castProbe.equals(castSignature(e))) throw new Cut("cast_probe_query_changed");
            if(!sampled) {
                if(!exactCastProbe) sampleWorld(g,observer,seed,knowledge);
                sampled=true;
            }
            var context=DecisionPlayer.context();
            var type=e.getQueryType();
            if(comparePaymentResources && type!=PlayerQueryEvent.QueryType.PLAY_MANA
                    && !(type==PlayerQueryEvent.QueryType.CHOOSE_ABILITY && e.getAbilities()!=null
                        && e.getAbilities().stream().allMatch(a -> a instanceof ActivatedAbility mana
                            && PaymentResources.ordinaryActivation(mana,g)))
                    && !(type==PlayerQueryEvent.QueryType.CHOOSE_CHOICE && activationDepth>1))
                throw new Cut("unsupported_resource_query");
            boolean publicGraveyardPayment=type==PlayerQueryEvent.QueryType.PICK_TARGET && context!=null
                && graveyardManaPayment(context.ability()) && context.target() instanceof TargetCardInYourGraveyard
                && (e.getCards()==null || g.getPlayer(observer).getGraveyard().containsAll(e.getCards()));
            boolean choosingActivation=activationDepth==0 && index==1 && e.getAbilities()!=null
                && (type==PlayerQueryEvent.QueryType.CHOOSE_ABILITY || type==PlayerQueryEvent.QueryType.PICK_ABILITY);
            if(index>0 && (activationDepth==0 && !choosingActivation || type==PlayerQueryEvent.QueryType.SELECT && e.getAbilities()==null
                    || type==PlayerQueryEvent.QueryType.PICK_TARGET && !publicGraveyardPayment && (e.getCards()!=null
                        || context!=null && context.target()!=null && context.target().getZone()==Zone.LIBRARY)))
                throw castPaymentCut("cast_probe_unsupported_query",type);
            if(type==PlayerQueryEvent.QueryType.PLAY_MANA && activationDepth==1 && g.getPlayer(observer) instanceof SimPlayer sim
                    && sim.paying instanceof SpellAbility spell && sim.unpaid!=null) {
                boolean canActivateMana=!sim.paymentSources(g).isEmpty();
                if(specialPaymentShortage(g,observer,spell,sim.unpaid,canActivateMana)
                        || !canActivateMana && g.getState().getSpecialActions().getControlledBy(observer,true).isEmpty()
                        && PaymentOptions.poolCannotComplete(g,observer,spell,sim.unpaid,deadline)) {
                    check();
                    throw new CastResult(true,false);
                }
            }
            var choices=new ArrayList<>(replayMenu(g,e));
            // A complete, cancel-only payment menu has no legal next payment.
            // An empty raw menu is different: it can mean enumeration was capped.
            if(index>0 && type==PlayerQueryEvent.QueryType.PLAY_MANA && activationDepth==1
                    && choices.equals(List.of(new Answer("sendPlayerBoolean",false))))
                throw new CastResult(true,false);
            if(type==PlayerQueryEvent.QueryType.PLAY_MANA || alternativeCostMenu(e)
                    || type==PlayerQueryEvent.QueryType.PICK_TARGET && context!=null && context.target()!=null
                        && context.ability() instanceof SpellAbility && context.ability().getTargets().contains(context.target())
                        && !context.target().isChosen(g))
                choices.remove(new Answer("sendPlayerBoolean",false)); // Abandoning a cast cannot complete it.
            if(choices.isEmpty()) throw castPaymentCut("cast_probe_empty_menu",type);
            if(castPaymentWitness && index>=path.size()) {
                if(castGreedyWitness==2) Collections.reverse(choices);
                choices.sort(Comparator.comparingInt(a -> castPaymentOrder(g,e,a)));
            }
            if(index>=path.size() && choices.size()>1 && castGreedyWitness==0)
                throw new Fork(choices,observer,trace,"cast_probe",false,Map.of());
            var answer=index<path.size()?path.get(index):choices.get(0);
            if(!choices.contains(answer)) throw castPaymentCut("cast_probe_invalid_answer",type);
            String binding=null;
            if(type==PlayerQueryEvent.QueryType.PLAY_MANA && continuationEligible && knownPaymentAnswer(g,e,answer))
                binding=castPlanKey(e);
            castPaymentTrace.add(new Recorded(castSignature(e),answer,binding));
            cursor++;trace.add(answer);
            return answer;
        }
        private boolean knownPaymentAnswer(Game game,PlayerQueryEvent event,Answer answer) {
            // Only use native pool applications and sources already present in
            // the snapshot. Special-action selection still goes through search.
            if(answer.action().equals("sendPlayerManaType")) return true;
            if(!answer.action().equals("sendPlayerUUID")) return false;
            var id=UUID.fromString(responses.getOrDefault(answer,answer).value().toString());
            return root.snapshot.getPermanent(id)!=null && game.getPermanent(id)!=null;
        }
        private int castPaymentOrder(Game g,PlayerQueryEvent event,Answer answer) {
            if(!(g.getPlayer(observer) instanceof SimPlayer sim) || sim.unpaid==null) return 0;
            var need=sim.unpaid.getUnpaid().getMana();
            if(event.getQueryType()==PlayerQueryEvent.QueryType.PLAY_MANA) {
                // Prefer spending a needed color (including exact {C}), then floating mana,
                // then adding a source. This changes order only; the engine proves the cast.
                if(answer.action().equals("sendPlayerManaType"))
                    return need.get(ManaType.valueOf(answer.value().toString()))>0?0:castGreedyWitness==2?2:1;
                if(answer.action().equals("sendPlayerUUID")) return castGreedyWitness==2?1:2;
                if("special".equals(answer.value())) return 3;
            }
            if(event.getAbilities()!=null && need.getGeneric()>0) {
                var actual=responses.getOrDefault(answer,answer);
                for(var ability:event.getAbilities()) if(ability.getId().toString().equals(actual.value()))
                    return graveyardManaPayment(ability)?0:1;
            }
            if(event.getQueryType()==PlayerQueryEvent.QueryType.PICK_TARGET) {
                var context=DecisionPlayer.context();
                if(context!=null && convokePayment(context.ability()) && answer.action().equals("sendPlayerUUID")) {
                    var actual=responses.getOrDefault(answer,answer);
                    var permanent=g.getPermanent(UUID.fromString(actual.value().toString()));
                    if(permanent!=null) {
                        var color=permanent.getColor(g);
                        int cover=(color.isWhite() && need.getWhite()>0?1:0)+(color.isBlue() && need.getBlue()>0?1:0)
                            +(color.isBlack() && need.getBlack()>0?1:0)+(color.isRed() && need.getRed()>0?1:0)
                            +(color.isGreen() && need.getGreen()>0?1:0);
                        // Save flexible creatures for later symbols. For hybrid costs the
                        // rough color count can be zero; keep those branches available.
                        return need.getGeneric()>0?cover:cover==0?6:cover;
                    }
                }
            }
            // Finish a legal selection instead of extending it gratuitously.
            if(event.getQueryType()==PlayerQueryEvent.QueryType.PICK_TARGET && Boolean.FALSE.equals(answer.value())) {
                var context=DecisionPlayer.context();
                if(context!=null && context.target()!=null && !context.target().getTargets().isEmpty()) return -1;
                return 1;
            }
            return 0;
        }
        private Cut castPaymentCut(String reason,PlayerQueryEvent.QueryType type) {
            return new Cut(castPaymentDiagnostics?reason+"_"+type.name():reason);
        }
        private void rememberPaymentFork(Game game,PlayerQueryEvent event,List<Answer> menu,Answer selected,int index) {
            if(paymentReplaySignature==null || paymentFork!=null || !observer.equals(event.getPlayerId())
                    || event.getAbilities()==null || event.getQueryType()!=PlayerQueryEvent.QueryType.CHOOSE_ABILITY) return;
            var routes=new HashMap<String,Answer>();
            for(var ability:event.getAbilities()) {
                String kind=convokePayment(ability)?"convoke":graveyardManaPayment(ability)?"delve":null;
                if(kind==null) continue;
                var actual=new Answer("sendPlayerUUID",ability.getId().toString());
                for(var answer:menu) if(responses.getOrDefault(answer,answer).equals(actual)) routes.put(kind,answer);
            }
            for(var entry:routes.entrySet()) if(entry.getValue().equals(selected)) {
                var colors=new TreeMap<String,Integer>();
                for(var permanent:game.getBattlefield().getAllActivePermanents(observer))
                    if(!permanent.isTapped() && permanent.isCreature(game))
                        colors.merge(permanent.getColor(game).toString(),1,Integer::sum);
                paymentFork=new PaymentFork(index,prefixShuffles,castSignature(event),entry.getKey(),Map.copyOf(routes),colors);
                return;
            }
        }
        Answer answer(Game g,PlayerQueryEvent e) {
            if(capturingBoundary) throw new Cut("rollback_snapshot_query");
            queries++;check();
            if(cursor<root.prefix.size()) {
                Recorded r=root.prefix.get(cursor);
                if(!r.signature().equals(signature(e)))
                    throw prefixMismatch(e,r,cursor,"prefix_signature_mismatch",null);
                // Only observed history gets this fast path, never searched
                // choices: their complete menus still determine branching and
                // paired evidence. Unusual payment zones fall back to the menu.
                if(profile("prefixValidation",() -> knownPrefixAnswer(g,e,r.answer()))) {
                    responses.clear();rememberPriorityChoice(e,r.answer());identityTrace.add(root.identityPrefix.get(cursor));
                    identityWitnesses.add(ReplayIdentity.witness(g,e,r.answer(),responses));cursor++;return r.answer();
                }
                List<Answer> menu=replayMenu(g,e);
                cursor++;
                if(!menu.contains(r.answer()))
                    throw prefixMismatch(e,r,cursor-1,"prefix_answer_unavailable",menu);
                rememberPaymentFork(g,e,menu,r.answer(),cursor-1);
                rememberPriorityChoice(e,r.answer());
                identityTrace.add(root.identityPrefix.get(cursor-1));
                identityWitnesses.add(ReplayIdentity.witness(g,e,r.answer(),responses));
                return r.answer();
            }
            if(paymentReplaySignature!=null) {
                if(!observer.equals(e.getPlayerId()) || !paymentReplaySignature.equals(castSignature(e))
                        || !(g.getPlayer(observer) instanceof SimPlayer sim)
                        || sim.unpaid==null || sim.paying==null) throw new Cut("payment_prompt_mismatch");
                var sources=sim.paymentSources(g);
                var types=PaymentOptions.poolTypes(g,observer,sim.paying,sim.unpaid);
                boolean special=!g.getState().getSpecialActions().getControlledBy(observer,true).isEmpty();
                if(sources.isEmpty() && !special)
                    types=PaymentOptions.completablePoolTypes(g,observer,sim.paying,sim.unpaid,types);
                var unpaid=sim.unpaid.getUnpaid().getText();
                boolean matches=paymentReplayUnpaid.equals(unpaid);
                throw new PaymentReplayResult(EngineMain.map("outcome",
                    matches && sources.isEmpty() && types.isEmpty() && !special?"payment_dead_end":"payment_changed",
                    "unpaid",unpaid,"capturedUnpaid",paymentReplayUnpaid,"usableSources",sources.size(),
                    "poolTypes",types,"specialPayment",special,"prefixLength",root.prefix.size()));
            }
            if(castProbe!=null) return castProbeAnswer(g,e);
            // Reproduce observed history first. Sampling at the current query
            // preserves reveals/draws/reordering that happened in the prefix.
            if(!sampled) {
                if(driverStartedNanos!=0) phaseNanos.merge("observedPrefixReplay",System.nanoTime()-driverStartedNanos,Long::sum);
                continuationVisible=new HashSet<>(SearchKnowledge.visible(g,observer));
                if(e.getCards()!=null) continuationVisible.addAll(e.getCards());
                for(var object:g.getStack())
                    if(!(object instanceof mage.game.stack.Spell spell) || !spell.isFaceDown(g))
                        continuationVisible.add(object.getId());
                profile("hiddenWorldSampling",() -> {sampleWorld(g,observer,seed,knowledge);return null;});sampled=true;
                if(packageSafe) packageLayout=CastWorldSharing.HiddenLayout.capture(g,observer);
            }
            if(openingSignature!=null) {
                var choices=replayMenu(g,e);
                if(choices.isEmpty() || choices.size()>64) throw new Cut("unsupported_opening_menu");
                if(cursor++==root.prefix.size()) {
                    var keep=new Answer("sendPlayerBoolean",false);
                    if(!observer.equals(e.getPlayerId()) || !openingSignature.equals(castSignature(e)) || !choices.contains(keep))
                        throw new Cut("opening_prompt_changed");
                    return keep;
                }
                if(choices.size()==1) return choices.get(0);
                // Each simulated player sees only their own observations. No
                // search over or ranking of alternative hidden future draws.
                String information=SearchTree.information(g,e,choices);
                var untried=openingChoices.get(information);
                if(untried==null) {
                    var observation=SearchPolicyObservation.policy(g,e,choices,responses);
                    var priors=SearchModel.POLICY.get().evaluate(List.of(observation),deadline).get(0).priors();
                    var ordered=new ArrayList<Integer>();
                    for(int i=0;i<choices.size();i++) ordered.add(i);
                    ordered.sort(Comparator.comparingDouble(i -> -priors[i]));
                    untried=new ArrayDeque<>(ordered);openingChoices.put(information,untried);
                }
                check();
                // On an unchanged prompt, try the next-ranked choice instead
                // of replaying the same cancelled or rejected activation.
                if(untried.isEmpty()) throw new Cut("opening_repeated_choice");
                return choices.get(untried.removeFirst());
            }
            int current=cursor-root.prefix.size();
            if(packageAttempt!=null && packageSafe && (!e.getPlayerId().equals(observer)
                    || current>0 && (e.getCards()!=null && !continuationVisible.containsAll(e.getCards())
                        || !CastWorldSharing.packageQuery(e)))) {
                countPhase("castWorldUnsupportedPrompt");packageSafe=false;packageAttempt.released=true;
            }
            if(!e.getPlayerId().equals(observer)) {
                // A public pass can match the live history, but also reveals
                // something about the opponent. Reuse it only as guidance.
                var context=DecisionPlayer.context();
                if(e.getQueryType()==PlayerQueryEvent.QueryType.SELECT && e.getAbilities()==null
                        && context!=null && context.purpose().equals("priority")
                        && (current>=path.size() || path.get(current).equals(new Answer("sendPlayerBoolean",false))))
                    continuationAfterOpponentPass=true;
                else continuationEligible=false;
            }
            if(belief!=null && !redetermined && current==belief.index() && e.getPlayerId().equals(belief.actor())) {
                var actorKnowledge=SearchKnowledge.capture(g,e.getPlayerId(),e);
                profile("actorBeliefSampling",() -> {
                    sampleWorld(g,e.getPlayerId(),seed+7919L*(belief.sample()+1),actorKnowledge);return null;
                });
                redetermined=true;
            }
            // An unexpanded naming choice is a value frontier, not a bad move.
            // Never fabricate a response, salvage a mismatched scripted path,
            // or use this frontier as proof that a cast completed.
            if(!verifyCast && !path.isEmpty() && current>=path.size() && wideNamingMenu(e)) {
                countPhase("wideNamingFrontiers");
                throw new DepthLimit();
            }
            List<Answer> menu=new ArrayList<>(replayMenu(g,e));
            var cycles=new HashSet<Answer>();
            var context=DecisionPlayer.context();
            if(!rollbackActions.isEmpty() && activationDepth==0 && e.getPlayerId().equals(observer)
                    && e.getQueryType()==PlayerQueryEvent.QueryType.SELECT && e.getAbilities()==null
                    && context!=null && context.purpose().equals("priority")) {
                // Only a matching source and compact state can be a cycle.
                // A compact match is never enough to discard an action.
                var candidates=rollbackCycleCandidates(menu);
                Set<UUID> repeated=null;
                if(!candidates.isEmpty()) {
                    countPhase("rollbackCycleCandidates");
                    repeated=rollbackActions.get(boundaryCycle(g,candidates).state());
                }
                if(repeated!=null) for(var answer:menu) if(answer.action().equals("sendPlayerUUID")
                        && repeated.contains(UUID.fromString(responses.getOrDefault(answer,answer).value().toString())))
                    cycles.add(answer);
                menu.removeAll(cycles);
            }
            if(menu.isEmpty()) {
                // Structural diagnostics only; no sampled hidden menu contents.
                unsupportedMenu=root.kind+":"+e.getQueryType()+":"+(cursor-root.prefix.size());
                throw new Cut("unsupported_followup_menu");
            }
            int index=cursor++-root.prefix.size();
            rebindPrivatePath(g,e,menu,index);
            ReplayFailureCapture.observe(this,g,e,menu,index);
            SearchMismatchDiagnostics.observe(this,g,e,menu,index);
            int branch=branches;
            // Factor a cast into engine prompts without charging strategic depth
            // for each combination. The priority action pays once; time, replay
            // and query limits still bound exploration of its package choices.
            boolean packaged=root.kind.equals("priority") && (index>0 || !root.prefix.isEmpty())
                && (activationDepth>0 && DecisionPlayer.activating(e.getPlayerId())
                    && switch(e.getQueryType()) {
                        case PLAY_MANA, PLAY_X_MANA, PICK_TARGET, CHOOSE_CHOICE, CHOOSE_MODE ->
                            context!=null && context.ability()!=null && !(context.ability() instanceof TriggeredAbility);
                        default -> castPlanAbilityMenu(e);
                    }
                    || castPlanAbilityMenu(e) && context!=null && context.purpose().equals("priority"));
            if(menu.size()>1) {
                if(packaged) countPhase("castPackageDepthCredits");
                else branches++;
            }
            if(index<path.size()) {
                Answer answer=path.get(index);
                if(cycles.contains(answer)) throw new RollbackCycle();
                if(!menu.contains(answer) && !(responses.containsKey(answer)
                        && menu.stream().anyMatch(candidate -> responses.getOrDefault(candidate,candidate).equals(responses.get(answer))))) {
                    // No card identities, hidden menu contents or player data.
                    mismatch=root.kind+":"+e.getQueryType()+":"+index+":"+answer.action();
                    mismatchCause=mismatchReason(g,e,answer,root,lineages(g,e,false));
                    rejectedPathIndex=index;
                    mismatchDetails=pathMismatchDetails(g,e,answer,menu);
                    if(e.getQueryType()==PlayerQueryEvent.QueryType.PICK_TARGET && answer.action().equals("sendPlayerUUID")) {
                        try {
                            UUID reference=UUID.fromString(answer.value().toString());
                            if(root.generatedTargetIds.contains(reference)) mismatchDetails.addAll(generatedReferenceDetails(g,e,reference));
                        } catch(IllegalArgumentException invalid) { /* Retain the ordinary path mismatch. */ }
                    }
                    throw new Cut("path_mismatch");
                }
                // Validate transport/menu membership before speculative payoff
                // probing: a doomed replay must not scan more abilities or mana.
                initialChoice(e,index,answer,branch);
                identityTrace.add(identityStep(g,e,answer,responses,identity,lineages(g,e,false)));
                identityWitnesses.add(ReplayIdentity.witness(g,e,answer,responses));
                trace.add(answer);continuationPrefix.add(new Recorded(signature(e),responses.getOrDefault(answer,answer)));
                recordContinuation(g,e,answer,menu.size()==1?"forced":"searched");
                return answer;
            }
            // Branch both players' choices. At the cap, value the current
            // position instead of inventing a continuation.
            boolean unstable=!g.getStack().isEmpty() || e.getQueryType()==PlayerQueryEvent.QueryType.PICK_TARGET
                || e.getQueryType()==PlayerQueryEvent.QueryType.PLAY_MANA;
            if(verifyCast && (!initialAttemptOpen && attemptObserved || menu.size()>1)) throw new Cut("cast_plan_path_ended");
            if((packaged || branch<depth+(unstable?2:0)) && menu.size()>1) {
                String information=SearchTree.information(g,e,menu);
                boolean deferred=SearchModel.DEFER_PRIORS.get() && SearchModel.POLICY.get()!=null
                    && !SearchModel.PROOF_ONLY.get() && !root.policyPriors.containsKey(information);
                Map<Answer,Double> priors=deferred?Map.of():
                    SearchModel.policyPriors(g,e,menu,responses,deadline,root,information);
                if(!deferred) menu.sort(Comparator.comparingDouble((Answer a) -> -priors.get(a)));
                boolean hiddenResponse=!e.getPlayerId().equals(observer)
                    && !SearchKnowledge.visible(g,e.getPlayerId()).containsAll(g.getPlayer(observer).getHand());
                var fork=new Fork(menu,e.getPlayerId(),trace,information,hiddenResponse,priors,true);
                fork.packagedChoice=packaged;
                if(packaged && e.getQueryType()==PlayerQueryEvent.QueryType.PLAY_MANA)
                    fork.tapRouteGroups=PaymentOptions.tapRouteGroups(g,menu,responses);
                if(continuationEligible && !trace.isEmpty()
                        && continuationVisible.containsAll(SearchKnowledge.visible(g,observer))
                        && (e.getCards()==null || continuationVisible.containsAll(e.getCards()))) {
                    var prefix=new ArrayList<>(root.prefix);prefix.addAll(continuationPrefix);
                    var state=SearchContinuation.state(g,observer);
                    if(state!=null) fork.continuation=new SearchContinuation.Witness(prefix,state,information,
                        continuationAfterOpponentPass || context!=null && context.purpose().equals("priority"));
                }
                if(deferred) fork.pendingPolicy=SearchPolicyObservation.policy(g,e,menu,responses);
                throw fork;
            }
            if(menu.size()>1) throw new DepthLimit();
            forcedFollow++;
            Answer answer=menu.get(0);
            if(!e.getPlayerId().equals(observer) && !answer.equals(new Answer("sendPlayerBoolean",false)))
                continuationEligible=false;
            initialChoice(e,index,answer,branch);
            identityTrace.add(identityStep(g,e,answer,responses,identity,lineages(g,e,false)));
            identityWitnesses.add(ReplayIdentity.witness(g,e,answer,responses));
            trace.add(answer);continuationPrefix.add(new Recorded(signature(e),responses.getOrDefault(answer,answer)));
            recordContinuation(g,e,answer,"forced");
            return answer;
        }
    }
    static boolean wideNamingMenu(PlayerQueryEvent event) {
        if(event.getQueryType()!=PlayerQueryEvent.QueryType.CHOOSE_CHOICE || event.getChoice()==null) return false;
        var choice=event.getChoice();
        if(!(choice instanceof mage.choices.ChoiceCreatureType) && !EngineMain.cardNaming(event)) return false;
        int size=choice.getKeyChoices().isEmpty()?choice.getChoices().size():choice.getKeyChoices().size();
        return size>64 || size==64 && !choice.isRequired();
    }
    static List<Answer> menu(Game g,PlayerQueryEvent e) {
        LinkedHashSet<Answer> result=new LinkedHashSet<>();
        var type=e.getQueryType();
        if(type==PlayerQueryEvent.QueryType.ASK || type==PlayerQueryEvent.QueryType.PLAY_X_MANA || type==PlayerQueryEvent.QueryType.CHOOSE_PILE) {
            result.add(new Answer("sendPlayerBoolean",false));result.add(new Answer("sendPlayerBoolean",true));
        } else if(type==PlayerQueryEvent.QueryType.AMOUNT) {
            if((long)e.getMax()-e.getMin()>64) return List.of();
            for(long n=e.getMin();n<=e.getMax();n++) result.add(new Answer("sendPlayerInteger",(int)n));
        } else if(type==PlayerQueryEvent.QueryType.MULTI_AMOUNT) {
            if(e.getMessages()==null || e.getMessages().size()>32) return List.of();
            // Large item ranges can have very few feasible allocations when
            // the total is small. Keep both answer and enumeration-work caps.
            int[] probes={4096};
            allocations(e,0,new ArrayList<>(),0,result,probes);
            if(probes[0]<0) return List.of();
        } else if(type==PlayerQueryEvent.QueryType.CHOOSE_CHOICE) {
            if(e.getChoice()!=null) {
                var choice=e.getChoice();
                Collection<String> keys=choice.getKeyChoices().isEmpty()?choice.getChoices():choice.getKeyChoices().keySet();
                for(String s:keys) result.add(new Answer("sendPlayerString",s));
                if(!choice.isRequired()) result.add(new Answer("sendPlayerBoolean",false));
            }
        } else {
            Set<UUID> ids=new LinkedHashSet<>();
            var opts=e.getOptions();
            // Target queries may display an entire zone while only a subset
            // is selectable (e.g. library searches). Never branch on display
            // cards when the engine supplied an authoritative legal-target set.
            if(type==PlayerQueryEvent.QueryType.PICK_TARGET && e.getTargets()!=null && !e.getTargets().isEmpty())
                ids.addAll(e.getTargets());
            else if(type==PlayerQueryEvent.QueryType.PICK_TARGET && opts!=null
                    && opts.get("possibleTargets") instanceof Collection<?> targets)
                for(Object id:targets) ids.add((UUID)id);
            else if(type!=PlayerQueryEvent.QueryType.SELECT) {
                if(e.getTargets()!=null) ids.addAll(e.getTargets());
                if(e.getCards()!=null) ids.addAll(e.getCards());
                if(e.getPerms()!=null) e.getPerms().forEach(p -> ids.add(p.getId()));
                if(e.getAbilities()!=null) e.getAbilities().forEach(a -> ids.add(a.getId()));
                if(e.getModes()!=null) ids.addAll(e.getModes().keySet());
                if(type==PlayerQueryEvent.QueryType.PICK_TARGET && e.getCards()!=null) {
                    // A displayed zone is not a legal target set. Apply the
                    // actual selection predicate, including controller/source
                    // context, before aliases, the menu cap or policy encoding.
                    var context=DecisionPlayer.context();
                    if(context!=null && context.playerId().equals(e.getPlayerId()) && context.target()!=null) {
                        var target=context.target();
                        UUID controller=target.getAffectedAbilityControllerId(e.getPlayerId());
                        ids.retainAll(target.possibleTargets(controller,context.ability(),g,new LinkedHashSet<>(ids)));
                    }
                }
            }
            if(type==PlayerQueryEvent.QueryType.SELECT) {
                if(opts!=null && opts.get("possibleAttackers") instanceof Collection<?> c) for(Object id:c) ids.add((UUID)id);
                else if(opts!=null && opts.get("possibleBlockers") instanceof Collection<?> c)
                    ids.addAll(BlockerOptions.selectable(g,e.getPlayerId(),c.stream().map(UUID.class::cast).toList()));
                else if(opts!=null && "PICK_ABILITY".equals(opts.get("queryType"))
                        && opts.get("possibleTargets") instanceof Collection<?> c) for(Object id:c) ids.add((UUID)id);
                else ids.addAll(profile("playableGeneration",() -> g.getPlayer(e.getPlayerId()).getPlayableObjects(g,Zone.ALL)).getObjects().keySet());
                result.add(new Answer("sendPlayerBoolean",false));
                if(opts!=null && opts.containsKey(Constants.Option.SPECIAL_BUTTON))
                    result.add(new Answer("sendPlayerString","special"));
            }
            if(type==PlayerQueryEvent.QueryType.PLAY_MANA) {
                Player p=g.getPlayer(e.getPlayerId());
                Ability paying=null;ManaCost unpaid=null;
                if(p instanceof SimPlayer sim) {paying=sim.paying;unpaid=sim.unpaid;ids.addAll(sim.paymentSources(g));}
                else if(p instanceof DecisionPlayer live && DecisionPlayer.context()!=null) {
                    var context=DecisionPlayer.context();paying=context.ability();unpaid=context.unpaid();
                    if(paying!=null) ids.addAll(live.paymentSourceIds(paying,g));
                }
                // HumanPlayer opens a separate special-payment picker (convoke,
                // delve, etc.) through this string response, not a source UUID.
                // Mirror its ManaCostsImpl gate and actor-specific mana actions.
                if(unpaid instanceof mage.abilities.costs.mana.ManaCostsImpl
                        && !g.getState().getSpecialActions().getControlledBy(p.getId(),true).isEmpty())
                    result.add(new Answer("sendPlayerString","special"));
                if(paying!=null && unpaid!=null) for(String mana:PaymentOptions.poolTypes(g,p.getId(),paying,unpaid))
                    result.add(new Answer("sendPlayerManaType",mana));
            }
            for(UUID id:ids) result.add(new Answer("sendPlayerUUID",id.toString()));
            if(!e.isRequired() && (type==PlayerQueryEvent.QueryType.PICK_TARGET || type==PlayerQueryEvent.QueryType.PLAY_MANA))
                result.add(new Answer("sendPlayerBoolean",false));
        }
        return result.size()>64?List.of():new ArrayList<>(result);
    }
    private static void allocations(PlayerQueryEvent e,int index,List<Integer> values,long sum,Set<Answer> answers,int[] probes) {
        if(answers.size()>64 || --probes[0]<0) return;
        if(index==e.getMessages().size()) {
            if(sum>=e.getMin() && sum<=e.getMax())
                answers.add(new Answer("sendPlayerString",String.join(" ",values.stream().map(Object::toString).toList())));
            return;
        }
        var item=e.getMessages().get(index);
        long suffixMin=0,suffixMax=0;
        for(int i=index+1;i<e.getMessages().size();i++) {
            var other=e.getMessages().get(i);
            if(other.max<other.min) return;
            suffixMin+=other.min;suffixMax+=other.max;
        }
        long low=Math.max((long)item.min,(long)e.getMin()-sum-suffixMax);
        long high=Math.min((long)item.max,(long)e.getMax()-sum-suffixMin);
        for(long n=low;n<=high && answers.size()<=64 && probes[0]>=0;n++) {
            values.add((int)n);allocations(e,index+1,values,sum+n,answers,probes);values.remove(values.size()-1);
        }
    }
    static void determinize(Game g,UUID observer,long seed) {
        SearchKnowledge.sample(g,observer,seed,SearchKnowledge.capture(g,observer,null));
    }
    static double score(Game g,UUID observer) {
        return score(g,observer,true);
    }
    static double score(Game g,UUID observer,boolean learned) {
        Player own=g.getPlayer(observer);
        if(own.hasLost()) return -1000000;
        if(own.hasWon()) return 1000000;
        if(own.hasDrew()) return 0;
        return learned?SearchModel.value(g,observer):0.;
    }
    static void horizon(Game g,String kind) {
        g.checkStateAndTriggered();
        if(g.checkIfGameIsOver()) return;
        // Engine priority windows include opponent responses and complete stack
        // resolution. Stop before advancing to another turn/unknown draw step.
        g.playPriority(g.getActivePlayerId(),kind.equals("priority"));
        if(kind.equals("attackers") || kind.equals("blockers")) {
            if(kind.equals("attackers")) {
                g.getCombat().selectBlockers(g);g.getCombat().acceptBlockers(g);
                g.checkStateAndTriggered();g.playPriority(g.getActivePlayerId(),false);
                if(g.checkIfGameIsOver()) return;
            }
            if(g.getCombat().hasFirstOrDoubleStrike(g)) {
                var step=new CombatDamageStep(true);g.getPhase().setStep(step);step.beginStep(g,g.getActivePlayerId());
                g.checkStateAndTriggered();g.playPriority(g.getActivePlayerId(),false);
                if(g.checkIfGameIsOver()) return;
            }
            var step=new CombatDamageStep(false);g.getPhase().setStep(step);step.beginStep(g,g.getActivePlayerId());
            g.checkStateAndTriggered();g.playPriority(g.getActivePlayerId(),false);
        }
    }
    static final class Budget {
        int nodes; final int max; final long deadline; final Map<String,Integer> failures=new LinkedHashMap<>();
        int workers=1;
        boolean stablePriority, compareResolvedOutcomes;
        CastPlanWitnesses castWitnesses;
        ReplayPriorityMenus priorityMenus;
        boolean verifyCast;
        boolean stableStackIdentity=true;
        // Not exposed as a live configuration switch; reference probes opt in.
        // Reference-only diagnostic probes may retain the old continuation to
        // inspect provenance. Production searches always use the default.
        boolean mergeUnchangedRollbacks=true;
        Map<String,Integer> scriptedCompletionFailures=new LinkedHashMap<>();
        Map<String,Integer> replayMismatches=new LinkedHashMap<>(),unsupportedMenus=new LinkedHashMap<>();
        Map<String,Integer> replayMismatchReasons=new LinkedHashMap<>(),replayMismatchDetails=new LinkedHashMap<>();
        List<Map<String,Object>> prefixMismatchExamples=new ArrayList<>(),replayMismatchExamples=new ArrayList<>();
        Map<String,Long> phaseNanos=new LinkedHashMap<>(),phaseCounts=new LinkedHashMap<>();
        Map<String,Long> legalityCopyCounts=new LinkedHashMap<>(),legalityCopyNanos=new LinkedHashMap<>();
        int[] forcedCompletionRescues={0};
        long[] replayNanos={0},snapshotCopyNanos={0};
        Budget(int max,int ms) {this(max,System.nanoTime()+ms*1000000L);}
        Budget(int max,long deadline) {this.max=max;this.deadline=deadline;}
        Budget share(int nodes,int ms) {
            var child=new Budget(nodes,Math.min(deadline,System.nanoTime()+ms*1000000L));
            child.workers=workers;
            child.legalityCopyCounts=legalityCopyCounts;child.legalityCopyNanos=legalityCopyNanos;
            child.stablePriority=stablePriority;child.mergeUnchangedRollbacks=mergeUnchangedRollbacks;
            child.compareResolvedOutcomes=compareResolvedOutcomes;
            child.castWitnesses=castWitnesses;child.priorityMenus=priorityMenus;
            child.stableStackIdentity=stableStackIdentity;
            child.replayMismatches=replayMismatches;child.unsupportedMenus=unsupportedMenus;child.phaseNanos=phaseNanos;child.phaseCounts=phaseCounts;
            child.replayMismatchReasons=replayMismatchReasons;child.replayMismatchDetails=replayMismatchDetails;
            child.prefixMismatchExamples=prefixMismatchExamples;child.replayMismatchExamples=replayMismatchExamples;
            child.scriptedCompletionFailures=scriptedCompletionFailures;
            child.forcedCompletionRescues=forcedCompletionRescues;child.replayNanos=replayNanos;child.snapshotCopyNanos=snapshotCopyNanos;return child;
        }
    }
    // Published by the leader at the driver boundary, before any horizon work.
    // Coordinator-only fields are separate from volatile worker publications.
    static final class PackageAttempt {
        volatile CastCheckpoint checkpoint;
        Fork fork;
        volatile boolean released;
        boolean finished;
        final boolean auditedRoot;
        PackageAttempt() {this(false);}
        PackageAttempt(boolean auditedRoot) {this.auditedRoot=auditedRoot;}
    }
    static final class CastCheckpoint {
        final Game game;
        final SearchKnowledge.Constraints knowledge;
        final ReplayIdentity identity;
        final List<Answer> trace;
        final List<Recorded> continuationPrefix,castPlan;
        final List<String> identityTrace;
        final List<ReplayIdentity.Witness> identityWitnesses;
        final Set<UUID> continuationVisible;
        final List<Map<String,Object>> continuationSteps;
        final UUID source,ability;
        final RollbackDiagnostics.Snapshot beforeAttempt;
        final int cursor,queries,forcedFollow,branches,omitted,nestedSuccesses,nestedManaSuccesses;
        final boolean otherCommitted,castPackageComplete,quietPriority;
        final Object menuScope;
        CastCheckpoint(Game game,Run run,SearchKnowledge.Constraints knowledge) {
            this.game=game;this.knowledge=knowledge;identity=run.identity.frozenCopy();
            trace=List.copyOf(run.trace);continuationPrefix=List.copyOf(run.continuationPrefix);
            castPlan=run.castPlan==null?null:List.copyOf(run.castPlan);identityTrace=List.copyOf(run.identityTrace);
            identityWitnesses=List.copyOf(run.identityWitnesses);continuationVisible=Set.copyOf(run.continuationVisible);
            continuationSteps=List.copyOf(run.continuation.steps);omitted=run.continuation.omitted;
            source=run.initialSource;ability=run.initialAbility;beforeAttempt=run.beforeAttempt;
            cursor=run.cursor;queries=run.queries;forcedFollow=run.forcedFollow;branches=run.branches;
            nestedSuccesses=run.nestedSuccesses;nestedManaSuccesses=run.nestedManaSuccesses;otherCommitted=run.otherCommitted;
            castPackageComplete=run.castPackageComplete;
            quietPriority=run.priorityMenus!=null && CastWorldSharing.quietPriorityNormalization(game);
            // Created only after a fully audited driver run. An equivalent
            // route from the same native root describes the same cast even
            // when a later depth/wave captures a new checkpoint object.
            menuScope=quietPriority && CastWorldSharing.eligible(run.root,run.observer)
                ?new ReplayPriorityMenus.CastPrefix(run.root.bindingStamp,trace):this;
        }
        void bindPriority(Run run) {
            if(quietPriority && run.priorityMenus!=null) {
                run.priorityCheckpoint=this;run.checkpointEntryQuery=run.queries;
                countPhase("continuationPriorityCheckpoints");
            }
        }
        void restore(Run run) {
            run.sampled=true;run.cursor=cursor;run.queries=queries;
            run.forcedFollow=forcedFollow;run.branches=branches;
            run.initialPriority=true;run.attemptObserved=true;run.attemptCommitted=true;
            run.initialSource=source;run.initialAbility=ability;
            run.beforeAttempt=beforeAttempt;run.nestedSuccesses=nestedSuccesses;
            run.nestedManaSuccesses=nestedManaSuccesses;run.otherCommitted=otherCommitted;
            run.trace.addAll(trace);run.continuationPrefix.addAll(continuationPrefix);
            run.continuationVisible=continuationVisible;
            run.continuation.steps.addAll(continuationSteps);run.continuation.omitted=omitted;
            run.identityTrace.addAll(identityTrace);run.identityWitnesses.addAll(identityWitnesses);
            run.castPlan=castPlan;run.castPackageComplete=castPackageComplete;
        }
    }
    static Object replay(Root root,UUID observer,List<Answer> path,int depth,Budget budget,long seed,
                         SearchKnowledge.Constraints knowledge,SearchTree.Belief belief) {
        return replay(root,observer,path,depth,budget,seed,knowledge,belief,null,null);
    }
    static Object replay(Root root,UUID observer,List<Answer> path,int depth,Budget budget,long seed,
                         SearchKnowledge.Constraints knowledge,SearchTree.Belief belief,
                         PackageAttempt attempt,CastCheckpoint checkpoint) {
        if(budget.nodes>=budget.max || System.nanoTime()>budget.deadline) return null;
        budget.nodes++;
        if(root.snapshot instanceof SearchDuel
                && root.rejectedPaths.contains(ReplayRejections.scope(root,observer,depth,seed,belief,knowledge,budget),path)) {
            budget.phaseCounts.merge("rejectedPrefixCacheHits",1L,Long::sum);return null;
        }
        Run run=checkpoint==null?new Run(root,observer,path,budget.deadline,depth,seed,knowledge):
            new Run(root,observer,path,budget.deadline,depth,seed,knowledge,checkpoint.identity.frozenCopy());
        RUN.set(run);
        run.belief=belief;run.packageAttempt=attempt;run.mergeUnchangedRollbacks=budget.mergeUnchangedRollbacks;
        if(belief==null) run.castWitnesses=budget.castWitnesses;
        run.verifyCast=budget.verifyCast;run.priorityMenus=budget.priorityMenus;
        run.identity.stackEnabled=budget.stableStackIdentity;
        long replayStarted=System.nanoTime();
        try {
            Game probe;
            long copyStarted=System.nanoTime();
            try {probe=(checkpoint==null?root.snapshot:checkpoint.game).copy();}
            finally {
                long elapsed=System.nanoTime()-copyStarted;budget.snapshotCopyNanos[0]+=elapsed;
                run.phaseNanos.merge("snapshotClone",elapsed,Long::sum);
            }
            run.replayGame=probe;
            if(probe.getPlayers().values().stream().anyMatch(p -> !(p instanceof SimPlayer)))
                throw new IllegalStateException("Replay snapshot must contain isolated simulation players");
            probe.addPlayerQueryEventListener(e -> { Player p=probe.getPlayer(e.getPlayerId());if(p instanceof SimPlayer sim) sim.event=e; });
            boolean depthLimited=false;
            try {
                if(checkpoint==null) {
                    run.packageSafe=attempt!=null && (attempt.auditedRoot || !path.isEmpty()
                        && CastWorldSharing.audit(probe,observer).allows(path.get(0)));
                    if(attempt!=null && !run.packageSafe) attempt.released=true;
                    run.driverStartedNanos=System.nanoTime();
                    profile("driverExecution",() -> {root.driver.run(probe);return null;});
                    if(run.packageSafe && run.attemptCommitted && !run.castPlanClosed && run.continuationEligible && !attempt.released) {
                        var postCast=CastWorldSharing.afterCast(probe,run);
                        if(postCast!=null) {
                            run.check();
                            long checkpointStarted=System.nanoTime();
                            try {
                                var snapshot=profile("castWorldCheckpointCopy",probe::copy);
                                var captured=new CastCheckpoint(snapshot,run,postCast);
                                attempt.checkpoint=captured;captured.bindPriority(run);
                                countPhase("castWorldCheckpoints");
                            } finally {budget.snapshotCopyNanos[0]+=System.nanoTime()-checkpointStarted;}
                        }
                    }
                    if(attempt!=null && attempt.checkpoint==null) {
                        if(run.packageSafe) countPhase("castWorldNoCheckpoint");
                        attempt.released=true;
                    }
                } else {
                    checkpoint.restore(run);
                    profile("hiddenWorldSampling",() -> {run.sampleWorld(probe,observer,seed,checkpoint.knowledge);return null;});
                    checkpoint.bindPriority(run);
                    if(run.castWitnesses!=null && run.castPlan!=null) {
                        var legacy=CastPlanWitnesses.legacyPrefix(run.castPlan);
                        if(!legacy.isEmpty()) run.castWitnesses.remember(legacy,run.trace,run.seed);
                    }
                    countPhase("castWorldResumes");
                }
                if(run.cursor<=root.prefix.size()) return null;
                if(run.verifyCast) return null;
                if(!root.kind.equals("mulligan")) profile("horizonContinuation",() -> {
                    // Resume the native continuation exactly once, including real
                    // trigger/priority timing. An unchanged cancellation returns
                    // normally; it neither resolves the stack nor ends the horizon.
                    if(!budget.stablePriority && depth>=4 && root.kind.equals("priority") && probe.getStep()!=null
                            && probe.getStep().getStepPart()==Step.StepPart.PRIORITY) {
                        run.extending=true;
                        try {probe.resume();} catch(HorizonEnd end) {
                            // The turn boundary is a normal leaf, subject to limits.
                        }
                    } else horizon(probe,root.kind);
                    return null;
                });
            } catch(DepthLimit limit) {depthLimited=true;}
            run.check();
            var player=probe.getPlayer(observer);
            boolean resolved=!depthLimited && (budget.stablePriority || !root.kind.equals("priority"));
            Object outcome;
            if(player.hasWon() || player.hasLost() || player.hasDrew()) {
                double terminal=score(probe,observer,false);
                if(!run.castPackageComplete || belief!=null || SearchModel.PROOF_ONLY.get()) outcome=terminal;
                else {
                    var leaf=new SearchTree.Leaf(0.,new double[0],true);
                    leaf.value=terminal;leaf.terminal=true;outcome=leaf;
                }
            } else if(SearchModel.PROOF_ONLY.get()) {
                // A bounded neutral unknown cannot prove a win/loss.
                var leaf=new SearchTree.Leaf(0.,new double[0],resolved);leaf.value=0.;outcome=leaf;
            } else if(SearchModel.POLICY.get()!=null) {
                outcome=new SearchTree.Leaf(SearchPolicyObservation.value(probe,observer,
                    run.initialPriority && (run.initialPass || run.attemptUncommitted && !run.otherCommitted)),resolved);
            } else {
                var leaf=new SearchTree.Leaf(0.,SearchModel.features(probe,observer),resolved);
                if(SearchModel.LEAVES.get()==null && !DEFER_LEAVES.get()) leaf.value=SearchModel.value(leaf.features);
                outcome=leaf;
            }
            if(outcome instanceof SearchTree.Leaf leaf) {
                leaf.rollbackContinuation=run.rollbackContinuations>0;
                if(resolved && budget.compareResolvedOutcomes && belief==null && !SearchModel.PROOF_ONLY.get()) {
                    try {leaf.resolvedOutcome=leaf.terminal?ResolvedOutcome.terminal((int)Math.signum(leaf.value)):
                        profile("resolvedOutcomeCapture",() -> ResolvedOutcome.capture(probe,observer));}
                    catch(RuntimeException unavailable) { /* Unsupported resource summary: abstain. */ }
                }
                leaf.commitment=run.commitment(probe,leaf);
                leaf.continuationTrace=run.initialPriority && !run.initialPass?run.continuation.snapshot():null;
                if(run.attemptCommitted) {
                    if(run.castPlan!=null) leaf.castPlan=List.copyOf(run.castPlan);
                    leaf.castPackageComplete=run.castPackageComplete;
                    leaf.castPlanStatus=run.castPlanStop!=null?run.castPlanStop:
                        run.castPlan==null?"no_recorded_prompt":"captured";
                }
                run.check(); // Provenance construction shares the replay deadline.
            }
            if(run.forcedFollow>(run.extending?96:24)) budget.forcedCompletionRescues[0]++;
            return outcome;
        } catch(VerifiedCast verified) {return verified;}
        catch(RollbackCycle cycle) {
            budget.failures.merge("unchanged_initial_rollback",1,Integer::sum);
            throw cycle;
        } catch(Fork fork) {
            if(attempt!=null && attempt.checkpoint==null && !attempt.released && run.packageSafe && fork.packagedChoice
                    && run.attemptObserved && run.continuationEligible && !fork.hiddenResponse
                    && run.packageLayout.unchanged(run.replayGame,observer)) attempt.fork=fork;
            return fork;
        }
        catch(Cut ex) {
            if(run.replayGame instanceof SearchDuel && run.rejectionCacheSafe && ReplayRejections.cacheable(ex.reason,run.mismatchCause,false,run.rejectedPathIndex)) {
                root.rejectedPaths.remember(ReplayRejections.scope(root,observer,depth,seed,belief,knowledge,budget),
                    path.subList(0,run.rejectedPathIndex+1));
                budget.phaseCounts.merge("rejectedPrefixesRemembered",1L,Long::sum);
            }
            budget.failures.merge(ex.reason,1,Integer::sum);
            if(run.mismatch!=null) budget.replayMismatches.merge(run.mismatch,1,Integer::sum);
            if(run.mismatchCause!=null) budget.replayMismatchReasons.merge(run.mismatchCause,1,Integer::sum);
            if(run.mismatchExample!=null && run.mismatchCause!=null) {
                run.mismatchExample.put("reason",run.mismatchCause);
                SearchMismatchDiagnostics.addExample(budget.replayMismatchExamples,run.mismatchExample);
            }
            if(run.prefixMismatchExample!=null && budget.prefixMismatchExamples.size()<4)
                budget.prefixMismatchExamples.add(Map.copyOf(run.prefixMismatchExample));
            for(String detail:run.mismatchDetails) budget.replayMismatchDetails.merge(detail,1,Integer::sum);
            if(run.unsupportedMenu!=null) budget.unsupportedMenus.merge(run.unsupportedMenu,1,Integer::sum);
            if(run.mismatch!=null) ReplayFailureCapture.capture(run,budget);
            return null;
        }
        catch(RuntimeException ex) {
            if(Boolean.getBoolean("mtg.ai.search.debug")) ex.printStackTrace(System.err);
            budget.failures.merge(ex.getClass().getSimpleName(),1,Integer::sum);return null;
        }
        finally {
            if(run.driverStartedNanos!=0 && !run.phaseNanos.containsKey("observedPrefixReplay"))
                run.phaseNanos.put("observedPrefixReplay",System.nanoTime()-run.driverStartedNanos);
            run.legalityCopyCounts.forEach((key,value) -> budget.legalityCopyCounts.merge(key,value,Long::sum));
            run.legalityCopyNanos.forEach((key,value) -> budget.legalityCopyNanos.merge(key,value,Long::sum));
            run.phaseNanos.forEach((key,value) -> budget.phaseNanos.merge(key,value,Long::sum));
            run.phaseCounts.forEach((key,value) -> budget.phaseCounts.merge(key,value,Long::sum));
            budget.replayNanos[0]+=System.nanoTime()-replayStarted;RUN.remove();
        }
    }
    private static double openingSample(Root root,UUID actor,String signature,SearchKnowledge.Constraints known,
                                        int sample,long deadline) {
        var run=new Run(root,actor,List.of(),deadline,0,1729L+8191L*sample,known);
        run.openingSignature=signature;run.openingChoices=new HashMap<>();
        RUN.set(run);
        try {
            run.check();
            var probe=(SearchDuel)root.snapshot.copy();run.replayGame=probe;
            probe.addPlayerQueryEventListener(e -> {
                if(probe.getPlayer(e.getPlayerId()) instanceof SimPlayer sim) sim.event=e;
            });
            root.driver.run(probe);
            if(run.cursor!=root.prefix.size()+1) throw new Cut("opening_prompt_not_reached");
            return scoreOpening(probe,run);
        } finally {RUN.remove();}
    }

    private static double scoreOpening(SearchDuel probe,Run run) {
        try {probe.playOpening();} catch(HorizonEnd done) { /* Score the reached opening. */ }
        run.check();
        var player=probe.getPlayer(run.observer);
        if(player.hasLost()) return -1.;
        if(player.hasWon()) return 1.;
        if(player.hasDrew()) return 0.;
        if(run.openingTurns!=2) throw new Cut("incomplete_opening");
        double value=SearchModel.POLICY.get().evaluate(List.of(SearchPolicyObservation.value(probe,run.observer,false)),run.deadline).get(0).value();
        run.check();return value;
    }

    private record OpeningSample(int index,double value) {}
    private static void openingJobs(double[] values,int[] completed,int workers,long deadline,
                                   IntFunction<DoubleSupplier> task) throws InterruptedException {
        int concurrency=Math.min(values.length,workers);
        if(concurrency<=1) {
            for(;completed[0]<values.length;completed[0]++) values[completed[0]]=task.apply(completed[0]).getAsDouble();
        } else try(var pool=new ParallelSearch(concurrency,false)) {
            var ready=new LinkedBlockingQueue<Future<OpeningSample>>();
            var jobs=new ArrayList<Future<OpeningSample>>(values.length);
            try {
                for(int i=0;i<values.length;i++) {
                    int index=i;var work=task.apply(index);
                    jobs.add(pool.simulate(() -> new OpeningSample(index,work.getAsDouble()),ready));
                }
                for(;completed[0]<values.length;completed[0]++) {
                    var job=ready.poll(Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
                    if(job==null) throw new Cut("time_limit");
                    var sample=ParallelSearch.result(job);
                    values[sample.index()]=sample.value();
                }
            } finally {jobs.forEach(job -> job.cancel(false));}
        }
    }
    static Map<String,Object> openingMulligan(Game game,PlayerQueryEvent event,int ms,int samples,int workers,
                                              OpeningMulligan config) {
        var actor=event.getPlayerId();int cards=game.getPlayer(actor).getHand().size();
        var live=root();
        if(cards<=1) return config.result(cards,samples,0,0.,"keep_last_card");
        if(live==null || !live.kind.equals("mulligan") || SearchModel.POLICY.get()==null)
            return config.result(cards,samples,0,0.,"opening_search_unavailable");
        long deadline=System.nanoTime()+ms*1_000_000L;
        int[] completed={0};
        var values=new double[samples];
        try {
            var known=SearchKnowledge.capture(game,actor,event);
            var signature=castSignature(event);
            openingJobs(values,completed,workers,deadline,index -> {
                var root=live.workerCopy();
                return () -> openingSample(root,actor,signature,known,index,deadline);
            });
            double total=0.;for(double value:values) total+=value;
            return config.result(cards,samples,completed[0],total,"complete");
        } catch(InterruptedException ex) {
            Thread.currentThread().interrupt();
            return config.result(cards,samples,completed[0],0.,"time_limit");
        } catch(Cut cut) {
            return config.result(cards,samples,completed[0],0.,cut.reason);
        } catch(SearchLeafBridge.Failure | RuntimeException unavailable) {
            return config.result(cards,samples,completed[0],0.,"opening_evaluator_unavailable");
        }
    }

    private static double openingBottomSample(Root root,UUID actor,UUID card,int keep,SearchKnowledge.Constraints known,
                                              int sample,long deadline) {
        var run=new Run(root,actor,List.of(),deadline,0,1729L+8191L*sample,known);
        // The first bottom card is bound by the live menu and applied directly.
        // Any remaining London selections and turn choices use observed policy inputs.
        run.openingSignature="bottom";run.openingChoices=new HashMap<>();run.cursor=1;run.sampled=true;
        RUN.set(run);
        try {
            run.check();
            var probe=(SearchDuel)root.snapshot.copy();run.replayGame=probe;
            probe.addPlayerQueryEventListener(e -> {
                if(probe.getPlayer(e.getPlayerId()) instanceof SimPlayer sim) sim.event=e;
            });
            run.sampleWorld(probe,actor,run.seed,known);
            var player=probe.getPlayer(actor);
            int size=player.getHand().size();
            if(!player.getHand().contains(card)) throw new Cut("opening_prompt_changed");
            player.putCardsOnBottomOfLibrary(new mage.cards.CardsImpl(List.of(card)),probe,null,true);
            while(player.getHand().size()>keep) {
                if(player.getHand().size()>=size) throw new Cut("opening_bottom_no_progress");
                size=player.getHand().size();run.check();
                var target=new mage.target.common.TargetCardInHand(new mage.filter.FilterCard(
                    "card ("+(size-keep)+" more) to put on the bottom of your library"));
                if(!player.chooseTarget(Outcome.Discard,target,null,probe) || target.getTargets().size()!=1)
                    throw new Cut("opening_bottom_unresolved");
                player.putCardsOnBottomOfLibrary(new mage.cards.CardsImpl(target.getTargets()),probe,null,true);
            }
            if(player.getHand().size()!=keep) throw new Cut("opening_bottom_unresolved");
            return scoreOpening(probe,run);
        } finally {RUN.remove();}
    }

    static Map<String,Object> openingBottom(Game game,PlayerQueryEvent event,List<Answer> allowed,int ms,int workers) {
        var actor=event.getPlayerId();var player=game.getPlayer(actor);
        int keep=SearchLondonMulligan.keepSize(game,actor);
        var policy=SearchModel.POLICY.get();
        if(policy==null || keep<1 || player.getHand().size()<=keep) return Map.of("status","unavailable");
        long deadline=System.nanoTime()+ms*1_000_000L;
        final int samples=2;
        int[] completed={0};
        try {
            var choices=menu(game,event).stream().filter(a -> a.action().equals("sendPlayerUUID")
                && (allowed==null || allowed.contains(a)) && player.getHand().contains(UUID.fromString(a.value().toString()))).toList();
            if(choices.size()<2) return Map.of("status","unavailable");
            var obs=SearchPolicyObservation.policy(game,event,choices,Map.of());
            var priors=policy.evaluate(List.of(obs),deadline).get(0).priors();
            var ranked=new ArrayList<Integer>();for(int i=0;i<choices.size();i++) ranked.add(i);
            ranked.sort(Comparator.comparingDouble(i -> -priors[i]));
            var shortlist=ranked.stream().limit(3).map(choices::get).toList();
            var known=SearchKnowledge.capture(game,actor,event);
            var live=new Root(game,"opening_bottom",ignored -> {});
            var values=new double[shortlist.size()*samples];
            openingJobs(values,completed,workers,deadline,index -> {
                var root=live.workerCopy();
                var card=UUID.fromString(shortlist.get(index%shortlist.size()).value().toString());
                return () -> openingBottomSample(root,actor,card,keep,known,index/shortlist.size(),deadline);
            });
            var rows=new ArrayList<Map<String,Object>>();
            for(int i=0;i<shortlist.size();i++) rows.add(EngineMain.map("action",shortlist.get(i).action(),
                "value",shortlist.get(i).value(),"scores",List.of(values[i],values[i+shortlist.size()])));
            return EngineMain.map("status","complete","keptSize",keep,"completedRollouts",completed[0],"candidates",rows);
        } catch(InterruptedException ex) {
            Thread.currentThread().interrupt();
            return EngineMain.map("status","time_limit","completedRollouts",completed[0]);
        } catch(Cut cut) {
            return EngineMain.map("status",cut.reason,"completedRollouts",completed[0]);
        } catch(SearchLeafBridge.Failure | RuntimeException unavailable) {
            return EngineMain.map("status","opening_evaluator_unavailable","completedRollouts",completed[0]);
        }
    }

    static Map<String,Object> search(Game live,PlayerQueryEvent event,int nodes,int depth,int ms) {
        return search(live,event,nodes,depth,ms,1);
    }
    static Map<String,Object> search(Game live,PlayerQueryEvent event,int nodes,int depth,int ms,int samples) {
        return search(live,event,nodes,depth,ms,samples,"ismcts",8);
    }
    static Map<String,Object> search(Game live,PlayerQueryEvent event,int nodes,int depth,int ms,int samples,String method,int batchSize) {
        return search(live,event,nodes,depth,ms,samples,method,batchSize,null);
    }
    static Map<String,Object> search(Game live,PlayerQueryEvent event,int nodes,int depth,int ms,int samples,String method,int batchSize,List<Answer> allowed) {
        return search(live,event,nodes,depth,ms,samples,method,batchSize,1,allowed);
    }
    static Map<String,Object> search(Game live,PlayerQueryEvent event,int nodes,int depth,int ms,int samples,String method,int batchSize,int workers,List<Answer> allowed) {
        if(workers<1 || workers>64) throw new IllegalArgumentException("Search workers must be 1..64");
        if(!method.equals("ismcts")) throw new IllegalArgumentException("Only ismcts action search is supported");
        if(batchSize<1 || batchSize>64) throw new IllegalArgumentException("Search batch size must be 1..64");
        Root root=ROOT.get();
        Map<String,Object> result=EngineMain.map("schemaVersion",1,"provenance","engine","actorId",event.getPlayerId(),
            "supported",false,"candidates",List.of(),"nodeLimit",nodes,"depthLimit",depth,"timeLimitMs",ms,
            "requestedSamples",samples,"depthAccounting",root!=null && root.kind.equals("priority")?
                "priority_cast_packages":"branching_choices","continuationCacheHit",false,
            "continuationTreeHit",false,"continuationReuseMode","fresh","inheritedTreeVisits",0,"inheritedEvidenceVisits",0);
        if(samples<1 || samples>8) throw new IllegalArgumentException("Action search samples must be 1..8");
        if(root==null || RUN.get()!=null || nodes==0) {result.put("reason","no_replayable_operation");return result;}
        if(live.getPlayers().size()!=2 || live.getPlayers().values().stream().anyMatch(p -> !p.getId().equals(p.getTurnControlledBy()))) {
            result.put("reason","unsupported_player_control");return result;
        }
        if(live.getBattlefield().getAllPermanents().stream().anyMatch(p -> p.isFaceDown(live))
                || live.getExile().getAllCards(live).stream().anyMatch(card -> card.isFaceDown(live))) {
            result.put("reason","unsupported_hidden_permanent_or_exile");return result;
        }
        rememberAbilities(root,event);
        List<Answer> choices=menu(live,event);
        result.put("offeredRootActions",choices.size());
        if(allowed!=null) choices=choices.stream().filter(allowed::contains).toList();
        result.put("searchedRootActions",choices.size());
        if(choices.size()<2 || choices.size()>64) {result.put("reason","unsupported_menu");return result;}
        long searchStarted=System.nanoTime();
        boolean liveTarget=requiresLiveTarget(event);
        boolean priorityPackageRoot=root.kind.equals("priority") && event.getQueryType()==PlayerQueryEvent.QueryType.SELECT;
        if(root.continuations.reuse(root,live,event,choices,samples,result,!liveTarget && !priorityPackageRoot)) {
            result.put("searchTimingMs",EngineMain.map("total",(System.nanoTime()-searchStarted)/1000000.,
                "replay",0.,"snapshotCopy",0.));
            return result;
        }
        result.put("budgetClass","full");
        result.put("effectiveNodeLimit",nodes);result.put("effectiveTimeLimitMs",ms);
        Budget budget=new Budget(nodes,searchStarted+ms*1000000L);
        budget.workers=workers;
        if(REUSE_PRIORITY_MENUS && root.kind.equals("priority")) budget.priorityMenus=new ReplayPriorityMenus();
        var query=event.getQueryType();
        budget.compareResolvedOutcomes=samples>=2 && choices.size()<=ResolvedOutcome.MAX_ACTIONS
            && (liveTarget && !root.kind.equals("mulligan") || root.kind.equals("priority")
                && query==PlayerQueryEvent.QueryType.SELECT && choices.contains(new Answer("sendPlayerBoolean",false)));
        if(root.kind.equals("priority") && root.prefix.isEmpty()) budget.castWitnesses=new CastPlanWitnesses();
        result.put("replayMismatchReasons",budget.replayMismatchReasons);
        result.put("prefixMismatchExamples",budget.prefixMismatchExamples);
        result.put("replayMismatchExamples",budget.replayMismatchExamples);
        result.put("replayMismatchDetails",budget.replayMismatchDetails);
        SearchKnowledge.Constraints knowledge;
        try {knowledge=SearchKnowledge.capture(live,event.getPlayerId(),event);}
        catch(Cut ex) {result.put("reason",ex.reason);return result;}
        // Finish the current engine priority window, including costs,
        // targets, replies and stack resolution, without resuming a turn.
        budget.stablePriority=true;
        result.put("priorityHorizon","current_priority_window");
        result.put("valueFeatures",SearchModel.features(live,event.getPlayerId()));
        result.put("actionFeatures",choices.stream().map(a -> EngineMain.map("action",a.action(),"value",a.value(),
            "features",SearchModel.actionFeatures(live,event.getPlayerId(),a))).toList());
        try {
            var tree=new InformationSetMcts(root,event.getPlayerId(),knowledge,budget,depth,samples,batchSize);
            tree.warmStart=root.continuations.takeWarmStart();
            tree.searchWithCoverage(live,choices,result,SearchModel.POLICY.get()==null?Map.of():
                    SearchModel.policyPriors(live,event,choices,Map.of(),budget.deadline,root));
        } catch(Cut | RuntimeException ex) {
            result.put("reason",ex instanceof Cut cut?cut.reason:"unsupported_information_search");
            if(!result.containsKey("deadlineWork")) {
                var profile=new SearchDeadlineProfile().snapshot(System.nanoTime(),budget.deadline,Map.of());
                profile.put("scope","search_failure");profile.put("roundAccountingAvailable",false);
                result.put("deadlineWork",profile);
            }
        }
        if(budget.castWitnesses!=null) recoverCastPlans(root,event.getPlayerId(),knowledge,samples,budget,result);
        result.put("searchTimingMs",EngineMain.map("total",(System.nanoTime()-searchStarted)/1000000.,
            "replay",budget.replayNanos[0]/1000000.,"snapshotCopy",budget.snapshotCopyNanos[0]/1000000.));
        result.put("evaluatedNodes",budget.nodes);result.put("discardedRollouts",budget.failures);
        result.put("scriptedCompletionFailures",new LinkedHashMap<>(budget.scriptedCompletionFailures));
        result.put("replayMismatches",budget.replayMismatches);
        result.put("unsupportedMenus",budget.unsupportedMenus);result.put("replayPhaseTimingMs",phaseTimes(budget));
        result.put("replayPhaseCounts",new LinkedHashMap<>(budget.phaseCounts));
        result.put("legalityCopyProfile",copyProfile(budget));
        if(budget.forcedCompletionRescues[0]>0) result.put("forcedCompletionRescues",budget.forcedCompletionRescues[0]);
        result.put("operation",root.kind);result.put("horizon","bounded_engine_operation");
        result.put("knownCardsPreserved",knowledge.knownCards());
        result.put("leafEvaluator",SearchModel.POLICY.get()!=null?"unified-policy-value":SearchModel.LEAVES.get()==null?"native":"external-batched");
        return result;
    }
    @SuppressWarnings("unchecked")
    static void recoverCastPlans(Root root,UUID observer,SearchKnowledge.Constraints knowledge,int samples,
                                         Budget budget,Map<String,Object> result) {
        var rows=(List<Map<String,Object>>)result.getOrDefault("rootVisitCandidates",result.get("candidates"));
        var ordered=new ArrayList<>(rows);
        ordered.sort(Comparator.comparingInt((Map<String,Object> row) -> ((Number)row.getOrDefault("visits",0)).intValue()).reversed());
        int required=(1<<samples)-1,probes=0,recovered=0,verified=0;
        long deadline=Math.min(budget.deadline,System.nanoTime()+25_000_000L);
        for(var row:ordered) {
            if(row.containsKey("castPlan") || ((Number)row.getOrDefault("visits",0)).intValue()==0) continue;
            var routes=budget.castWitnesses.routes(new Answer((String)row.get("action"),row.get("value")));
            if(routes.isEmpty()) continue;
            var plan=CastPlanWitnesses.sharedPrefix(routes,required);
            if(plan.isEmpty() && probes<samples*2 && System.nanoTime()<deadline) {
                // Try the route supported in the most worlds first. Replays are
                // strictly capped, stop at commit and never enter value search.
                var sorted=new ArrayList<>(routes);
                sorted.sort(Comparator.comparingInt((CastPlanWitnesses.Route r) -> Integer.bitCount(r.worlds())).reversed());
                for(var route:sorted) {
                    int worlds=route.worlds();
                    for(int s=0;s<samples;s++) if((worlds&(1<<s))==0) {
                        if(probes>=samples*2 || budget.nodes>=budget.max || System.nanoTime()>=deadline) break;
                        var probe=new Budget(1,deadline);probe.verifyCast=true;probe.stableStackIdentity=budget.stableStackIdentity;
                        probes++;
                        Object replay;
                        try {replay=replay(root,observer,route.path(),1,probe,1729L+104729L*s,knowledge,null);}
                        catch(RollbackCycle cycle) {replay=null;}
                        budget.nodes+=probe.nodes;
                        budget.replayNanos[0]+=probe.replayNanos[0];budget.snapshotCopyNanos[0]+=probe.snapshotCopyNanos[0];
                        if(!(replay instanceof VerifiedCast cast) || !CastPlanWitnesses.startsWith(cast.plan,route.plan())) break;
                        worlds|=1<<s;
                    }
                    if(worlds==required) {plan=route.plan();verified++;break;}
                }
            }
            if(!plan.isEmpty()) {row.put("castPlan",CastPlanWitnesses.dto(plan));recovered++;}
        }
        if(recovered>0 || probes>0) result.put("castPlanRecovery",EngineMain.map("exported",recovered,
            "verificationReplays",probes,"verifiedRoutes",verified));
    }
    static Map<String,Object> copyProfile(Budget budget) {
        var times=new LinkedHashMap<String,Double>();
        budget.legalityCopyNanos.forEach((k,v) -> times.put(k,v/1000000.));
        return EngineMain.map("schemaVersion",1,"scope","all_depth_passes","counts",new LinkedHashMap<>(budget.legalityCopyCounts),
            "workerMs",times,"semantics","Isolated playable-calculation copies by bounded caller category; overlapping worker time, not wall shares.");
    }
    static Map<String,Double> phaseTimes(Budget budget) {
        Map<String,Double> result=new LinkedHashMap<>();
        budget.phaseNanos.forEach((key,value) -> result.put(key,value/1000000.));return result;
    }
    static boolean covers(Double[] values,int mask) {
        for(int s=0;s<values.length;s++) if((mask&(1<<s))!=0 && values[s]==null) return false;
        return true;
    }
    static int sharedSamples(Double[][] values,int samples,int required) {
        int best=0,bestCandidates=1;
        for(int mask=1;mask<(1<<samples);mask++) if(Integer.bitCount(mask)>=required) {
            int count=0;for(var row:values) if(covers(row,mask)) count++;
            if(count>bestCandidates || count>=2 && count==bestCandidates && Integer.bitCount(mask)>Integer.bitCount(best)) {
                best=mask;bestCandidates=count;
            }
        }
        return best;
    }
}
