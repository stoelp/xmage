package mtg.ai;

import java.util.*;
import mage.game.Game;

/** Observer snapshots for exact replay-cycle matching and diagnostic counters.
 * Never supplies outcome labels, rewards, or policy features. */
final class RollbackDiagnostics {
    static final boolean DETAILED="1".equals(System.getenv("MTG_AI_SEARCH_ROLLBACK_DETAILS"));
    static final class Snapshot {
        private final String state,unavailable;
        // Compact, playability-free identity is only a negative filter. A
        // match must still materialize and compare the exact legacy identity.
        private String compact;
        private Snapshot resolved,details;
        private java.util.function.Supplier<Snapshot> materialize,pending;
        private java.util.function.Supplier<String> compactPending;
        private final Map<String,String> sections;
        private final Map<String,Map<String,String>> battlefield;
        private final boolean battlefieldAvailable;
        Snapshot(String state,Map<String,String> sections,Map<String,Map<String,String>> battlefield,
                 boolean battlefieldAvailable,String unavailable) {
            this.state=state;this.unavailable=unavailable;
            this.sections=Map.copyOf(sections);
            var copy=new HashMap<String,Map<String,String>>();
            battlefield.forEach((id,fields) -> copy.put(id,Map.copyOf(fields)));
            this.battlefield=Map.copyOf(copy);this.battlefieldAvailable=battlefieldAvailable;
        }
        private Snapshot(String state,java.util.function.Supplier<Snapshot> pending) {
            this(state,Map.of(),Map.of(),false,"none");this.pending=pending;
        }
        private static Snapshot deferred(java.util.function.Supplier<String> compact,
                                         java.util.function.Supplier<Snapshot> materialize) {
            var snapshot=new Snapshot(null,Map.of(),Map.of(),false,"none");
            snapshot.compactPending=compact;snapshot.materialize=materialize;return snapshot;
        }
        private synchronized Snapshot full() {
            if(materialize!=null) {resolved=materialize.get();materialize=null;}
            return resolved==null?this:resolved;
        }
        String state() {var full=full();return full==this?state:full.state();}
        String unavailable() {var full=full();return full==this?unavailable:full.unavailable();}
        private synchronized boolean available() {
            return materialize!=null || resolved!=null && resolved.available() || state!=null;
        }
        synchronized void discardUnused() {
            // A committed activation has no rollback comparison. Release its
            // isolated game promptly instead of retaining it in leaf caches.
            if(materialize!=null) {
                materialize=null;compactPending=null;
                resolved=RollbackDiagnostics.unavailable("not_required_after_commit");
            }
        }
        private synchronized boolean hasCompact() {return compact!=null || compactPending!=null;}
        synchronized String compact() {
            if(compactPending!=null) {compact=compactPending.get();compactPending=null;}
            return compact;
        }
        synchronized boolean detailsPending() {return materialize!=null || pending!=null || resolved!=null && resolved.detailsPending();}
        private synchronized Snapshot details() {
            var full=full();if(full!=this) return full.details();
            if(pending!=null) {details=pending.get();pending=null;compactPending=null;}
            return details==null?this:details;
        }
        Map<String,String> sections() {return details().sections;}
        Map<String,Map<String,String>> battlefield() {return details().battlefield;}
        boolean battlefieldAvailable() {return details().battlefieldAvailable;}
    }
    record Trace(Snapshot before,Snapshot after,int nestedSuccesses,int nestedManaSuccesses,
                 int laterSuccesses,int laterManaSuccesses) {}
    record Difference(Set<String> sections,Set<String> battlefieldFields,int added,int removed,int changed) {}

    static boolean compactDifference(Snapshot before,Snapshot after) {
        if(before==null || after==null || !before.hasCompact() || !after.hasCompact()) return false;
        String left=before.compact(),right=after.compact();
        return left!=null && right!=null && !left.equals(right);
    }
    static boolean sameState(Snapshot before,Snapshot after) {
        if(before==null || after==null) return false;
        if(before.hasCompact() && after.hasCompact()) {
            String left=before.compact(),right=after.compact();
            if(left!=null && right!=null && !left.equals(right)) return false;
        }
        return before.state()!=null && before.state().equals(after.state());
    }
    static Snapshot unavailable(String reason) {return new Snapshot(null,Map.of(),Map.of(),false,reason);}
    private static ActionSearch.SimPlayer query(Game game,UUID observer) {
        var actor=game.getPlayer(observer);
        var priority=game.getPlayer(game.getPriorityPlayerId());
        var sim=actor instanceof ActionSearch.SimPlayer p && p.answeringQuery?p:
            priority instanceof ActionSearch.SimPlayer p && p.answeringQuery?p:null;
        if(sim!=null) sim.ensureQueryContext(sim.legalityContext());
        if(sim!=null && sim.queryRollbackGame!=game) {
            sim.queryRollbackGame=game;sim.queryRollbackFrozen=null;sim.queryRollbackLegality=null;
            sim.queryRollbackSnapshots.clear();
        }
        return sim;
    }
    static Snapshot capture(Game game,UUID observer) {
        var sim=query(game,observer);
        var cached=sim==null?null:sim.queryRollbackSnapshots.get(observer);
        if(cached!=null) {ActionSearch.countPhase("rollbackSnapshotCacheHits");return cached;}
        long generation=sim==null?0:sim.queryGeneration;
        var known=ActionSearch.profile("rollbackKnowledge",() -> SearchKnowledge.capture(game,observer,null));
        var result=ownedSnapshot(EngineMain.playerViewFrozen(game,observer,true),known);
        if(sim!=null && generation==sim.queryGeneration) sim.queryRollbackSnapshots.put(observer,result);
        return result;
    }
    static Snapshot captureBefore(Game game,UUID observer) {
        var sim=query(game,observer);
        var cached=sim==null?null:sim.queryRollbackSnapshots.get(observer);
        if(cached!=null) {ActionSearch.countPhase("rollbackSnapshotCacheHits");return cached;}
        var known=ActionSearch.profile("rollbackKnowledge",() -> SearchKnowledge.capture(game,observer,null));
        return compactSnapshot(game,observer,known);
    }
    /** The post-cancellation game is still current: do not clone it merely to
     * read it later. A compact difference proves non-equivalence; a compact
     * match still requires the complete, freshly computed legality identity.
     */
    static Snapshot captureAfter(Game game,UUID observer,Snapshot before) {
        if(DETAILED) return captureBefore(game,observer);
        var known=ActionSearch.profile("rollbackKnowledge",() -> SearchKnowledge.capture(game,observer,null));
        var view=EngineMain.playerViewFrozen(game,observer,false);
        String compact=ActionSearch.profile("rollbackCompactIdentity",() -> identity(view,known));
        ActionSearch.countPhase("rollbackAfterCopiesAvoided");
        String previous=before==null?null:before.compact();
        if(previous!=null && !previous.equals(compact)) {
            var different=new Snapshot(null,Map.of(),Map.of(),false,"compact_changed");
            different.compact=compact;
            ActionSearch.countPhase("rollbackAfterLegalityAvoided");
            return different;
        }
        var priority=game.getPlayer(game.getPriorityPlayerId());
        if(priority!=null && observer.equals(priority.getTurnControlledBy())) {
            java.util.function.Supplier<Object> build=() -> EngineMain.playableView(game,priority);
            var exact=new LinkedHashMap<>(view);
            exact.put("canPlayObjects",FrozenJson.freeze(priority instanceof ActionSearch.SimPlayer sim?
                sim.readOnlyQuery(build):build.get()));
            return ownedSnapshot(exact,known,compact);
        }
        return ownedSnapshot(view,known,compact);
    }
    /** Fresh exact identity for cycle lookup, without unused diagnostic sections. */
    static Snapshot captureIdentity(Game game,UUID observer) {
        // Eager snapshots have immutable exact identities and can be reused
        // only until this explicit read-only query closes.
        return new Snapshot(capture(game,observer).state(),Map.of(),Map.of(),false,"identity_only");
    }
    static Snapshot captureCycleIdentity(Game game,UUID observer,Set<String> candidates) {
        var known=ActionSearch.profile("rollbackKnowledge",() -> SearchKnowledge.capture(game,observer,null));
        var view=EngineMain.playerViewFrozen(game,observer,false);
        String compact=ActionSearch.profile("rollbackCompactIdentity",() -> identity(view,known));
        if(!candidates.contains(compact)) {
            ActionSearch.countPhase("rollbackCycleExactChecksAvoided");
            return unavailable("compact_changed");
        }
        // A compact match is only a candidate. The full legal overlay still
        // decides equality, and the current read-only menu may supply it.
        var priority=game.getPlayer(game.getPriorityPlayerId());
        if(priority!=null && observer.equals(priority.getTurnControlledBy())) {
            var exact=new LinkedHashMap<>(view);
            java.util.function.Supplier<Object> build=() -> EngineMain.playableView(game,priority);
            exact.put("canPlayObjects",priority instanceof ActionSearch.SimPlayer sim?sim.readOnlyQuery(build):build.get());
            return new Snapshot(identity(exact,known),Map.of(),Map.of(),false,"identity_only");
        }
        return new Snapshot(compact,Map.of(),Map.of(),false,"identity_only");
    }
    // Shared only by snapshots of one explicitly frozen read-only query. The
    // live query may close before materialization; closures retain this holder,
    // never a live game or a cache keyed merely by an equal visible board.
    static final class FrozenLegality {
        final Game game;private Object playable;
        FrozenLegality(Game game) {this.game=game;}
        Object get() {
            if(playable==null) {
                var actor=game.getPlayer(game.getPriorityPlayerId());
                java.util.function.Supplier<Object> build=() -> EngineMain.playableView(game,actor);
                playable=FrozenJson.freeze(actor instanceof ActionSearch.SimPlayer sim?sim.readOnlyQuery(build):build.get());
                ActionSearch.countPhase("rollbackLegalityMaterializations");
            } else ActionSearch.countPhase("rollbackLegalityMaterializationReuses");
            return playable;
        }
    }
    private static Snapshot compactSnapshot(Game game,UUID observer,SearchKnowledge.Constraints known) {
        var view=EngineMain.playerViewFrozen(game,observer,false);
        var priority=game.getPlayer(game.getPriorityPlayerId());
        if(priority==null || !observer.equals(priority.getTurnControlledBy())) return ownedSnapshot(view,known);
        // Reuse legality only while the same player's explicit read-only query
        // is still open. Never infer cache validity from an equal visible board.
        if(priority instanceof ActionSearch.SimPlayer sim && sim.answeringQuery
                && sim.queryPlayableGame==game && sim.queryPlayableObjects!=null) {
            var exact=new LinkedHashMap<>(view);
            exact.put("canPlayObjects",sim.playableView(game));
            ActionSearch.countPhase("rollbackLegalityReuses");return ownedSnapshot(exact,known);
        }
        ActionSearch.countPhase("rollbackCompactCaptures");
        // Freeze the game before it advances, but defer the two nested legality
        // simulations until an exact comparison actually needs playability.
        var sim=query(game,observer);
        Game frozen;
        if(sim!=null && sim.queryRollbackFrozen!=null) {
            frozen=sim.queryRollbackFrozen;ActionSearch.countPhase("rollbackFrozenCopyReuses");
        } else {
            frozen=ActionSearch.profile("rollbackSnapshotCopy",game::copy);
            ActionSearch.countPhase("rollbackFrozenCopies");
            if(sim!=null) sim.queryRollbackFrozen=frozen;
        }
        FrozenLegality legality;
        if(sim!=null && sim.queryRollbackLegality!=null) legality=sim.queryRollbackLegality;
        else {
            legality=new FrozenLegality(frozen);
            if(sim!=null) sim.queryRollbackLegality=legality;
        }
        // Each snapshot owns its materializer/discard state and detached DTO;
        // repeated exact comparisons share only frozen legality computation.
        var run=ActionSearch.currentRun();
        long deadline=run==null?Long.MAX_VALUE:run.deadline;
        // Committed activations never need the digest or full legality. Both
        // computations use only the capture-time DTO and knowledge snapshot.
        return Snapshot.deferred(() -> ActionSearch.profile("rollbackCompactIdentity",() -> identity(view,known)),() -> {
            if(System.nanoTime()>=deadline) return unavailable("deadline");
            boolean previous=run!=null && run.capturingBoundary;
            if(run!=null) run.capturingBoundary=true;
            try {
                return ActionSearch.profile("rollbackMaterialization",() -> {
                    var exact=new LinkedHashMap<>(view);
                    exact.put("canPlayObjects",legality.get());
                    return ownedSnapshot(exact,known);
                });
            } catch(ActionSearch.Cut cut) {return unavailable("snapshot_cut:"+cut.reason);}
            catch(RuntimeException failure) {return unavailable("snapshot_error:"+failure.getClass().getSimpleName());}
            finally {if(run!=null) run.capturingBoundary=previous;}
        });
    }
    static String identity(Map<?,?> view,SearchKnowledge.Constraints known) {
        return ActionSearch.observerState(EngineMain.map("view",view,"knownHands",known.hands,
            "knownLibraries",known.libraries,"knownTop",known.top));
    }
    private static Object freeze(Object value) {return FrozenJson.freeze(value);}
    static Snapshot snapshot(Map<?,?> view,SearchKnowledge.Constraints known) {
        // Capture detached values now; never consult the mutable game when
        // diagnostics are requested later. Equality/cycle checks need only the
        // exact identity, not per-field hashes for every successful activation.
        return ownedSnapshot((Map<?,?>)freeze(view),known);
    }
    // Only freshly constructed, detached playerView DTOs may take this path.
    // Public/test callers keep defensive snapshot semantics above. The view
    // remains private to the lazy diagnostic closure and is never mutated.
    private static Snapshot ownedSnapshot(Map<?,?> frozen,SearchKnowledge.Constraints known) {
        return ownedSnapshot(frozen,known,null);
    }
    private static Snapshot ownedSnapshot(Map<?,?> frozen,SearchKnowledge.Constraints known,String knownCompact) {
        var knowledge=new SearchKnowledge.Constraints();
        known.hands.forEach((id,cards) -> knowledge.hands.put(id,Set.copyOf(cards)));
        known.libraries.forEach((id,cards) -> knowledge.libraries.put(id,Set.copyOf(cards)));
        known.top.forEach((id,cards) -> knowledge.top.put(id,List.copyOf(cards)));
        boolean alreadyThin=frozen.containsKey("canPlayObjects") && frozen.get("canPlayObjects")==null;
        // The compact identity differs only by the null playability overlay.
        // A supplied digest is exact only when that same field is already null.
        String state;
        if(alreadyThin && knownCompact!=null) {
            state=knownCompact;ActionSearch.countPhase("rollbackExactDigestReuses");
        } else state=ActionSearch.profile("rollbackIdentity",() -> identity(frozen,knowledge));
        var snapshot=new Snapshot(state,() -> diagnosticSnapshot(state,frozen,knowledge));
        snapshot.compact=alreadyThin?state:knownCompact;
        if(snapshot.compact==null) snapshot.compactPending=() -> {
            var thin=new LinkedHashMap<Object,Object>(frozen);thin.put("canPlayObjects",null);
            return identity(thin,knowledge);
        };
        return snapshot;
    }
    private static Snapshot diagnosticSnapshot(String state,Map<?,?> view,SearchKnowledge.Constraints known) {
        var cards=new HashMap<String,Map<String,String>>();
        boolean available=view.get("players") instanceof List<?>;
        if(view.get("players") instanceof List<?> players) for(var player:players) {
            if(!(player instanceof Map<?,?> p)) {available=false;continue;}
            Object battlefield=p.get("battlefield");
            Collection<?> values;
            if(battlefield instanceof Map<?,?> map) values=map.values();
            else if(battlefield instanceof List<?> list) values=list;
            else {available=false;continue;}
            String controllerGroup=ActionSearch.observerState(EngineMain.map("playerId",p.get("playerId"),
                "id",p.get("id"),"name",p.get("name")));
            for(var item:values) {
                if(!(item instanceof Map<?,?> card) || !(card.get("id") instanceof String id)) {available=false;continue;}
                var fields=new HashMap<String,String>();
                card.forEach((field,value) -> {
                    if(!ActionSearch.PROGRESS_IGNORED.contains(field.toString()))
                        fields.put(field.toString(),ActionSearch.observerState(value));
                });
                fields.put("controllerGroup",controllerGroup);
                if(cards.put(id,fields)!=null) available=false;
            }
        }
        return new Snapshot(state,ActionSearch.observerSections(view,known),cards,available,"none");
    }
    static Difference difference(Snapshot before,Snapshot after) {
        var sections=new TreeSet<String>(before.sections().keySet());sections.addAll(after.sections().keySet());
        sections.removeIf(k -> Objects.equals(before.sections().get(k),after.sections().get(k)));
        var fields=new TreeSet<String>();int added=0,removed=0,changed=0;
        if(before.battlefieldAvailable() && after.battlefieldAvailable()) {
            for(String id:before.battlefield().keySet()) {
                var next=after.battlefield().get(id);
                if(next==null) {removed++;continue;}
                var previous=before.battlefield().get(id);
                var keys=new TreeSet<>(previous.keySet());keys.addAll(next.keySet());
                keys.removeIf(k -> Objects.equals(previous.get(k),next.get(k)));
                if(!keys.isEmpty()) {changed++;fields.addAll(keys);}
            }
            for(String id:after.battlefield().keySet()) if(!before.battlefield().containsKey(id)) added++;
            if(added+removed>0) fields.add("identity");
            if(sections.contains("view.players.battlefield") && fields.isEmpty()) fields.add("ordering_or_container");
        }
        return new Difference(Set.copyOf(sections),Set.copyOf(fields),added,removed,changed);
    }
    static final class Accumulator {
        final boolean detailed;
        Accumulator() {this(true);}
        Accumulator(boolean detailed) {this.detailed=detailed;}
        int visits,equivalent,different,unavailable,unrecorded,added,removed,changed,detailsUnavailable;
        final Map<String,Integer> sections=new TreeMap<>(),fields=new TreeMap<>(),reasons=new TreeMap<>();
        final Map<String,Integer> callbacks=new TreeMap<>(),callbackVisits=new TreeMap<>();
        void callback(String kind,int count,boolean equal) {
            callbacks.merge(kind,count,Integer::sum);
            if(count>0) {callbackVisits.merge(kind,1,Integer::sum);if(equal) callbackVisits.merge("equivalent:"+kind,1,Integer::sum);}
        }
        void add(Trace trace) {
            visits++;
            if(trace==null) {unrecorded++;return;}
            var before=trace.before();var after=trace.after();
            boolean knownDifferent=compactDifference(before,after);
            boolean equal=!knownDifferent && sameState(before,after);
            callback("nestedSuccesses",trace.nestedSuccesses(),equal);callback("nestedManaSuccesses",trace.nestedManaSuccesses(),equal);
            callback("laterSuccesses",trace.laterSuccesses(),equal);callback("laterManaSuccesses",trace.laterManaSuccesses(),equal);
            if(before==null || after==null || !knownDifferent && (before.state()==null || after.state()==null)) {
                unavailable++;
                // A successful activation has no after-cancellation snapshot.
                // Do not materialize its unused before image just for telemetry.
                if(before==null || !before.available()) reasons.merge("before:"+(before==null?"not_captured":before.unavailable()),1,Integer::sum);
                if(after==null || !after.available()) reasons.merge("after:"+(after==null?"not_captured":after.unavailable()),1,Integer::sum);
            } else if(equal) equivalent++;
            else {
                different++;
                if(!detailed || before.state()==null || after.state()==null) {detailsUnavailable++;return;}
                var diff=difference(before,after);
                for(String key:diff.sections()) sections.merge(key,1,Integer::sum);
                for(String key:diff.battlefieldFields()) fields.merge(key,1,Integer::sum);
                added+=diff.added();removed+=diff.removed();changed+=diff.changed();
                if(!before.battlefieldAvailable() || !after.battlefieldAvailable()) detailsUnavailable++;
            }
        }
        Map<String,Object> dto() {
            return EngineMain.map("schemaVersion",1,"visits",visits,"equivalentVisits",equivalent,"differentVisits",different,
                "unavailableVisits",unavailable,"unrecordedVisits",unrecorded,"changedSections",new TreeMap<>(sections),
                "battlefieldFields",new TreeMap<>(fields),"battlefieldAdded",added,"battlefieldRemoved",removed,
                "battlefieldChanged",changed,"battlefieldDetailsUnavailableVisits",detailsUnavailable,
                "unavailableReasons",new TreeMap<>(reasons),"successfulCallbacks",new TreeMap<>(callbacks),
                "visitsWithSuccessfulCallbacks",new TreeMap<>(callbackVisits));
        }
    }
}
