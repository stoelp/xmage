package mtg.ai;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.google.gson.*;
import mage.abilities.Ability;
import mage.game.Game;
import mage.game.events.PlayerQueryEvent;

/** Opt-in PRIVATE engine reproductions, never observations or training samples. */
public final class ReplayFailureCapture {
    static final long DEFAULT_BYTES=64L*1024*1024;
    static final int MAX_QUERIES=256;
    static final ThreadLocal<Integer> SLOT=ThreadLocal.withInitial(() -> 0);
    static final ThreadLocal<Boolean> REPLAYING=ThreadLocal.withInitial(() -> false);
    static final ThreadLocal<ActionSearch.Run> LAST=new ThreadLocal<>();
    static final AtomicInteger WRITTEN=new AtomicInteger();
    private static final Map<String,Integer> CAPTURE_KINDS=new HashMap<>();
    // Reserve before serialization. Attempts, including failed writes, remain
    // bounded; repeated early menu defects cannot consume every capture slot.
    static synchronized boolean reserveCapture(int limit,int perKind,String kind) {
        if(limit<1 || limit>100 || perKind<1 || perKind>100) return false;
        if(WRITTEN.get()==0) CAPTURE_KINDS.clear();
        int count=CAPTURE_KINDS.getOrDefault(kind,0);
        if(WRITTEN.get()>=limit || count>=perKind) return false;
        WRITTEN.incrementAndGet();CAPTURE_KINDS.put(kind,count+1);return true;
    }
    static Path testDirectory;
    static int testLimit=4,testPerKind=1;
    static long testBytes=DEFAULT_BYTES;
    static final Gson JSON=new Gson();
    record Operation(String kind,UUID actor,Ability source,UUID defender)
            implements ActionSearch.Driver,Serializable {
        Operation {source=source==null?null:source.copy();}
        public void run(Game game) {
            switch(kind) {
                case "priority" -> game.getPlayer(actor).priority(game);
                case "attackers" -> game.getCombat().selectAttackers(game);
                case "blockers" -> {
                    game.getPlayer(actor).selectBlockers(source==null?null:source.copy(),game,defender);
                    if(!game.getCombat().checkBlockRestrictions(game.getPlayer(defender),game)) throw new ActionSearch.Cut();
                    game.getCombat().acceptBlockers(game);
                }
                case "mulligan" -> {
                    if(game.getPlayer(actor).chooseMulligan(game)) game.mulligan(actor);
                    else game.endMulligan(actor);
                }
                case "resolution" -> ((SearchDuel)game).resolve();
                case "state_and_triggers" -> game.checkStateAndTriggered();
                default -> throw new IllegalArgumentException("Unknown replay operation");
            }
        }
    }
    record Reference(boolean present,String zone,int incarnation,String objectClass,UUID source) implements Serializable {}
    record Query(UUID actor,String type,List<ActionSearch.Answer> menu,
                 Map<ActionSearch.Answer,Reference> references,Map<ActionSearch.Answer,String> abilityDescriptions,
                 String message,PlayerQueryEvent event,DecisionPlayer.Context context,
                 Map<ActionSearch.Answer,String> bindings,Map<ActionSearch.Answer,String> transportBindings) implements Serializable {
        Query(UUID actor,String type,List<ActionSearch.Answer> menu,Map<ActionSearch.Answer,Reference> references,
              Map<ActionSearch.Answer,String> descriptions,String message,PlayerQueryEvent event,DecisionPlayer.Context context) {
            this(actor,type,menu,references,descriptions,message,event,context,Map.of(),Map.of());
        }
    }
    static boolean enabled() {
        return testDirectory!=null || System.getenv("MTG_AI_REPLAY_CAPTURE_DIR")!=null;
    }
    static void observe(ActionSearch.Run run,Game game,PlayerQueryEvent event,List<ActionSearch.Answer> menu,int index) {
        try {observeQuery(run,game,event,menu,index);}
        catch(RuntimeException failure) {
            // Diagnostic collection must never turn a legal replay into a cut.
            if(!run.root.failureCaptured) System.err.println("Private replay query capture failed: "+failure.getClass().getSimpleName());
            run.root.failureCaptured=true;run.auditExpected=null;run.auditActual=null;run.auditRequested=null;
        }
    }
    static void observePrefix(ActionSearch.Run run,PlayerQueryEvent event,ActionSearch.Recorded expected,
                              List<ActionSearch.Answer> menu,int index) {
        if(!enabled() || run.root.failureCaptured) return;
        try {
            String[] signature=expected.signature().split(":",3);
            var expectedBindings=invert(run.root.liveAbilities.get(index));
            var expectedTransport=invert(run.root.liveTransportAbilities.get(index));
            run.auditExpected=new Query(UUID.fromString(signature[0]),signature[1],List.of(expected.answer()),
                Map.of(),Map.of(),"recorded prefix",null,null,expectedBindings,expectedTransport);
            // A signature mismatch has not generated a replay menu. Do not
            // manufacture a query or register identities just for diagnostics.
            var actualBindings=menu==null?Map.<ActionSearch.Answer,String>of():bindings(run,run.replayGame,event,menu,false);
            var actualTransport=menu==null?Map.<ActionSearch.Answer,String>of():bindings(run,run.replayGame,event,menu,true);
            run.auditActual=new Query(event.getPlayerId(),event.getQueryType().name(),menu==null?List.of():List.copyOf(menu),
                Map.of(),Map.of(),event.getMessage(),event,DecisionPlayer.context(),actualBindings,actualTransport);
            run.auditRequested=expected.answer();
        } catch(RuntimeException failure) {
            run.auditExpected=null;run.auditActual=null;run.auditRequested=null;
        }
    }
    static void observeQuery(ActionSearch.Run run,Game game,PlayerQueryEvent event,List<ActionSearch.Answer> menu,int index) {
        if(!REPLAYING.get()) {
            if(!enabled() || run.root.failureCaptured) return;
            int limit=testDirectory!=null?testLimit:Integer.parseInt(System.getenv().getOrDefault("MTG_AI_REPLAY_CAPTURE_LIMIT","4"));
            if(WRITTEN.get()>=limit) return;
        }
        boolean mismatch=index<run.path.size() && !menu.contains(run.path.get(index))
            && !run.responses.containsKey(run.path.get(index));
        var key=List.copyOf(run.trace);
        if(!mismatch && (run.root.auditQueries.size()>=MAX_QUERIES || run.root.auditQueries.containsKey(key))) return;
        var references=new LinkedHashMap<ActionSearch.Answer,Reference>();
        var inspected=new ArrayList<>(menu);
        if(index<run.path.size() && !menu.contains(run.path.get(index))) inspected.add(run.path.get(index));
        for(var answer:inspected) if(answer.action().equals("sendPlayerUUID")) {
            try {
                var actual=run.responses.getOrDefault(answer,answer);
                UUID id=UUID.fromString(actual.value().toString());
                if(!run.responses.containsKey(answer)) {
                    if(run.root.generatedAliasIds.contains(id)) id=run.identity.live(id);
                    else if(run.root.liveIdentity.generated(id)) id=run.identity.live(run.root.liveIdentity.object(id));
                }
                UUID reference=id;
                var ability=event.getAbilities()==null?null:event.getAbilities().stream()
                    .filter(a -> a.getId().equals(reference)).findFirst().orElse(null);
                var object=id==null?null:game.getObject(id);
                UUID source=ability==null?id:ability.getSourceId();
                // Read existing provenance only; diagnostics must not register
                // a new stack/token binding or change replay eligibility.
                UUID sourceKey=run.identity.object(source);
                var birth=run.identity.stack.bindings.get(source);
                if(birth!=null) sourceKey=birth.stable;
                references.put(answer,new Reference(ability!=null || object!=null || id!=null && game.getPlayers().containsKey(id),
                    ability==null?String.valueOf(id==null?null:game.getState().getZone(id)):String.valueOf(ability.getZone()),
                    source==null?-1:game.getState().getZoneChangeCounter(source),
                    ability!=null?ability.getClass().getName():object==null?"none":object.getClass().getName(),
                    sourceKey));
            } catch(IllegalArgumentException invalid) { /* Not an object reference. */ }
        }
        var descriptions=new LinkedHashMap<ActionSearch.Answer,String>();
        if(event.getAbilities()!=null) for(var ability:event.getAbilities()) {
            var actual=new ActionSearch.Answer("sendPlayerUUID",ability.getId().toString());
            var stable=menu.stream().filter(answer -> run.responses.getOrDefault(answer,answer).equals(actual)).findFirst().orElse(actual);
            descriptions.put(stable,JSON.toJson(Arrays.asList(ability.getClass().getName(),ability.getAbilityType(),
                ability.getZone(),ability.getManaCosts().getText(),ability.getManaCostsToPay().getText(),ability.getCosts().getText(),
                ability.getRule(),ActionSearch.selectionIdentity(ability,game,event.getPlayerId(),null))));
        }
        // History retains detached data only, not hundreds of prior probe game
        // graphs through mutable event/ability objects. The actual failure's
        // full event/context is serialized synchronously with its bundle.
        var bindings=bindings(run,game,event,menu,false);
        var transport=bindings(run,game,event,menu,true);
        var current=new Query(event.getPlayerId(),event.getQueryType().name(),List.copyOf(menu),references,
            descriptions,event.getMessage(),mismatch?event:null,mismatch?DecisionPlayer.context():null,bindings,transport);
        if(mismatch) {
            run.auditExpected=run.root.auditQueries.get(key);run.auditActual=current;run.auditRequested=run.path.get(index);
        } else if(run.root.auditQueries.size()<MAX_QUERIES) run.root.auditQueries.putIfAbsent(key,current);
    }
    static Map<ActionSearch.Answer,String> invert(Map<String,ActionSearch.Answer> bindings) {
        if(bindings==null) return Map.of();
        var result=new LinkedHashMap<ActionSearch.Answer,String>();
        var ambiguous=new HashSet<ActionSearch.Answer>();
        bindings.forEach((key,answer) -> {if(result.putIfAbsent(answer,key)!=null) ambiguous.add(answer);});
        ambiguous.forEach(result::remove);return Collections.unmodifiableMap(result);
    }
    static Map<ActionSearch.Answer,String> bindings(ActionSearch.Run run,Game game,PlayerQueryEvent event,
                                                   List<ActionSearch.Answer> menu,boolean transport) {
        var result=new LinkedHashMap<ActionSearch.Answer,String>();
        if(event.getAbilities()!=null) run.lineages(game,event,transport).forEach((key,abilities) -> {
            if(abilities.size()!=1) return;
            var actual=new ActionSearch.Answer("sendPlayerUUID",abilities.get(0).toString());
            var stable=menu.stream().filter(a -> run.responses.getOrDefault(a,a).equals(actual)).findFirst().orElse(actual);
            result.put(stable,key);
        });
        return Collections.unmodifiableMap(result);
    }
    static final class Bundle implements Serializable {
        private static final long serialVersionUID=1L;
        final int schema,slot,depth;
        final Game snapshot;
        final String kind;
        final ActionSearch.Driver driver;
        final ReplayIdentity identity;
        final List<ActionSearch.Recorded> prefix;
        final List<ActionSearch.ObservedShuffle> observedShuffles;
        final List<String> identityPrefix;
        final List<ReplayIdentity.Witness> witnesses;
        final Map<Integer,Map<String,ActionSearch.Answer>> abilities,transportAbilities;
        final Map<String,ActionSearch.Answer> ordering;
        final Map<String,Map<ActionSearch.Answer,Double>> priors;
        final Set<UUID> generated,aliases;
        final Map<ActionSearch.Answer,UUID> privateOccurrences;
        final Map<List<ActionSearch.Answer>,String> privateAbilityOccurrences;
        final UUID permanentExileId;
        final Map<UUID,Set<UUID>> visible;
        final Map<List<ActionSearch.Answer>,Query> queries;
        final UUID observer;
        final List<ActionSearch.Answer> path;
        final long seed;
        final SearchKnowledge.Constraints knowledge;
        final SearchTree.Belief belief;
        final boolean stablePriority,stableStack,mergeRollbacks,unified,proofOnly,deferLeaves;
        final double[] weights,policyWeights,residual;
        final Query expected,actual;
        final ActionSearch.Answer requested;
        final int failedIndex;
        final String failure,manifestHash,javaRuntime,javaVendor;
        final String paymentSignature,paymentUnpaid;
        Bundle(ActionSearch.Run run,ActionSearch.Budget budget,String manifestHash) {
            this.schema=1;this.manifestHash=manifestHash;
            javaRuntime=System.getProperty("java.runtime.version");javaVendor=System.getProperty("java.vendor");
            var root=run.root;snapshot=root.snapshot;kind=root.kind;driver=root.driver;identity=root.liveIdentity;
            prefix=List.copyOf(root.prefix);observedShuffles=List.copyOf(root.observedShuffles);
            identityPrefix=List.copyOf(root.identityPrefix);witnesses=List.copyOf(root.identityWitnesses);
            transportAbilities=new HashMap<>(root.liveTransportAbilities);
            abilities=new HashMap<>(root.liveAbilities);ordering=new LinkedHashMap<>(root.ordering);priors=new LinkedHashMap<>(root.policyPriors);
            generated=Set.copyOf(root.generatedTargetIds);aliases=Set.copyOf(root.generatedAliasIds);
            privateOccurrences=Map.copyOf(root.privateOccurrences);
            privateAbilityOccurrences=new HashMap<>(root.privateAbilityOccurrences);
            permanentExileId=snapshot.getExile().getPermanentExile().getId();
            visible=new HashMap<>(root.continuationVisible);queries=new HashMap<>(root.auditQueries);
            slot=SLOT.get();observer=run.observer;path=List.copyOf(run.path);depth=run.depth;seed=run.seed;
            knowledge=run.knowledge;belief=run.belief;
            stablePriority=budget.stablePriority;stableStack=budget.stableStackIdentity;
            mergeRollbacks=budget.mergeUnchangedRollbacks;
            unified=SearchModel.POLICY.get()!=null;proofOnly=SearchModel.PROOF_ONLY.get();
            deferLeaves=ActionSearch.DEFER_LEAVES.get() || SearchModel.LEAVES.get()!=null;
            weights=SearchModel.WEIGHTS.get().clone();policyWeights=SearchModel.PRIORS.get().clone();residual=SearchModel.RESIDUAL.get().clone();
            expected=run.auditExpected;actual=run.auditActual;requested=run.auditRequested;
            failedIndex=run.cursor-root.prefix.size()-1;failure=run.mismatchCause;
            paymentSignature=run.paymentReplaySignature;paymentUnpaid=run.paymentReplayUnpaid;
        }
        ActionSearch.Root restore() {
            var root=new ActionSearch.Root(snapshot,kind,driver,identity);
            root.prefix.addAll(prefix);root.identityPrefix.addAll(identityPrefix);root.identityWitnesses.addAll(witnesses);
            if(observedShuffles!=null) root.observedShuffles.addAll(observedShuffles);
            root.liveAbilities.putAll(abilities);root.ordering.putAll(ordering);root.policyPriors.putAll(priors);
            if(transportAbilities!=null) root.liveTransportAbilities.putAll(transportAbilities);
            root.generatedTargetIds.addAll(generated);root.generatedAliasIds.addAll(aliases);
            root.continuationVisible.putAll(visible);root.auditQueries.putAll(queries);
            if(privateAbilityOccurrences!=null) root.privateAbilityOccurrences.putAll(privateAbilityOccurrences);
            if(privateOccurrences!=null) root.privateOccurrences.putAll(privateOccurrences);
            else {
                // Older trusted bundles retain this detached birth provenance
                // in their expected query, but not a transport registry.
                var history=new ArrayList<Query>(queries.values());if(expected!=null) history.add(expected);
                for(var query:history) for(var entry:query.references().entrySet()) {
                    var ref=entry.getValue();
                    if(ref.present() && ref.objectClass().equals("mage.game.permanent.PermanentToken") && ref.source()!=null)
                        root.privateOccurrences.put(entry.getKey(),ref.source());
                }
            }
            return root;
        }
    }
    static final class LimitedOutput extends FilterOutputStream {
        long remaining;
        LimitedOutput(OutputStream output,long max) {super(output);remaining=max;}
        public void write(int value) throws IOException {if(remaining--<=0) throw new IOException("Capture byte limit");out.write(value);}
        public void write(byte[] bytes,int offset,int size) throws IOException {
            if(size>remaining) throw new IOException("Capture byte limit");remaining-=size;out.write(bytes,offset,size);
        }
    }
    static void capture(ActionSearch.Run run,ActionSearch.Budget budget) {
        if(REPLAYING.get()) {LAST.set(run);return;}
        if(!enabled() || run.root.failureCaptured) return;
        run.root.failureCaptured=true;
        Path temporary=null,sidecar=null;
        try {
            int limit=testDirectory!=null?testLimit:Integer.parseInt(System.getenv().getOrDefault("MTG_AI_REPLAY_CAPTURE_LIMIT","4"));
            long max=testDirectory!=null?testBytes:Long.parseLong(System.getenv().getOrDefault("MTG_AI_REPLAY_CAPTURE_MAX_BYTES",Long.toString(DEFAULT_BYTES)));
            int perKind=testDirectory!=null?testPerKind:Integer.parseInt(System.getenv().getOrDefault("MTG_AI_REPLAY_CAPTURE_PER_KIND_LIMIT","1"));
            String kind=run.mismatchCause+":"+(run.paymentReplaySignature!=null?run.paymentReplayUnpaid:
                run.auditActual==null?"unknown":run.auditActual.type());
            if(max<1 || max>512L*1024*1024 || !reserveCapture(limit,perKind,kind)) return;
            if(!(run.root.driver instanceof Serializable)) throw new IOException("Nonserializable replay operation");
            Path directory=testDirectory!=null?testDirectory:Path.of(System.getenv("MTG_AI_REPLAY_CAPTURE_DIR"));
            if(!directory.isAbsolute() || Files.isSymbolicLink(directory) || !Files.isDirectory(directory)) throw new IOException("Unsafe capture directory");
            var permissions=Files.getPosixFilePermissions(directory);
            if(permissions.stream().anyMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"))) throw new IOException("Capture directory must be private");
            temporary=Files.createTempFile(directory,"failure-",".bin",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            var digest=MessageDigest.getInstance("SHA-256");
            String manifestHash=sha256(directory.resolve("manifest.json"));
            try(var stream=new ObjectOutputStream(new LimitedOutput(new DigestOutputStream(Files.newOutputStream(temporary),digest),max))) {
                stream.writeObject(new Bundle(run,budget,manifestHash));
            }
            sidecar=Path.of(temporary+".json");
            Files.createFile(sidecar,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(sidecar,JSON.toJson(EngineMain.map("schemaVersion",1,"sha256",HexFormat.of().formatHex(digest.digest()),
                "bytes",Files.size(temporary),"sessionManifest","manifest.json","manifestSha256",manifestHash,"failure",run.mismatchCause,"captureKind",kind,
                "privateHiddenState",true,"javaRuntime",System.getProperty("java.runtime.version"),"javaVendor",System.getProperty("java.vendor"))));
            temporary=null;sidecar=null;
        } catch(Exception failure) {
            // Never print serialized state, paths, card identities or exception messages.
            System.err.println("Private replay capture failed: "+failure.getClass().getSimpleName());
        } finally {
            for(Path path:new Path[]{temporary,sidecar}) if(path!=null) try {Files.deleteIfExists(path);} catch(IOException ignored) {}
        }
    }
    static String sha256(Path path) throws IOException {
        try {
            var digest=MessageDigest.getInstance("SHA-256");
            try(var stream=new DigestInputStream(Files.newInputStream(path),digest)) {stream.transferTo(OutputStream.nullOutputStream());}
            return HexFormat.of().formatHex(digest.digest());
        } catch(NoSuchAlgorithmException impossible) {throw new IllegalStateException(impossible);}
    }
    static void restorePermanentExile(mage.game.Exile exile,UUID capturedId) throws IOException {
        if(exile.getPermanentExile()!=null) return;
        // XMage uses a random static key for permanent exile. Serialization
        // retains the writer JVM's key, not the reader's. Preserve every card
        // and repair only that sentinel zone, including historical game copies.
        var candidates=exile.getExileZones().stream().filter(zone -> capturedId!=null
            ? capturedId.equals(zone.getId()) : "Permanent - Exile".equals(zone.getName())).toList();
        if(candidates.size()!=1) throw new IOException("Ambiguous serialized permanent exile zone");
        var previous=candidates.get(0);
        UUID localId=new mage.game.Exile().getPermanentExile().getId();
        exile.getExileZones().remove(previous);
        exile.createZone(localId,"Permanent").addAll(previous);
    }
    static Bundle read(Path path) throws IOException,ClassNotFoundException {
        var exiles=new ArrayList<mage.game.Exile>();
        try(var stream=new ObjectInputStream(Files.newInputStream(path)) {
            {enableResolveObject(true);}
            protected Object resolveObject(Object object) {
                if(object instanceof mage.game.Exile exile) exiles.add(exile);
                return object;
            }
        }) {
            stream.setObjectInputFilter(info -> info.depth()>512 || info.references()>2000000 || info.streamBytes()>512L*1024*1024
                || info.arrayLength()>4000000?ObjectInputFilter.Status.REJECTED:ObjectInputFilter.Status.UNDECIDED);
            Object value=stream.readObject();
            if(!(value instanceof Bundle bundle) || bundle.schema!=1) throw new IOException("Unsupported capture schema");
            if(!Objects.equals(bundle.manifestHash,sha256(path.toAbsolutePath().getParent().resolve("manifest.json"))))
                throw new IOException("Capture manifest checksum mismatch");
            for(var exile:exiles) restorePermanentExile(exile,bundle.permanentExileId);
            return bundle;
        }
    }
    static Map<String,Integer> multiset(Collection<String> values) {
        var counts=new HashMap<String,Integer>();values.forEach(v -> counts.merge(v,1,Integer::sum));return counts;
    }
    static Map<String,Object> querySummary(Query expected,Query actual,ActionSearch.Answer requested) {
        var result=new LinkedHashMap<String,Object>();
        result.put("expectedQueryAvailable",expected!=null);result.put("actualQueryAvailable",actual!=null);
        result.put("expectedQueryType",expected==null?null:expected.type());
        result.put("actualQueryType",actual==null?null:actual.type());
        if(expected!=null && actual!=null) {
            result.put("queryTypeChanged",!expected.type().equals(actual.type()));
            result.put("actorChanged",!expected.actor().equals(actual.actor()));
            result.put("expectedMenuSize",expected.menu().size());result.put("actualMenuSize",actual.menu().size());
            result.put("menuChanged",!new HashSet<>(expected.menu()).equals(new HashSet<>(actual.menu())));
            // Compare detached descriptions, not regenerated wire IDs. These
            // structural booleans never expose private lineage strings.
            result.put("abilityDescriptionsChanged",!multiset(expected.abilityDescriptions().values())
                .equals(multiset(actual.abilityDescriptions().values())));
            result.put("bindingTelemetryAvailable",expected.bindings()!=null && actual.bindings()!=null);
            if(expected.bindings()!=null && actual.bindings()!=null) {
                String binding=expected.bindings().get(requested);
                String transport=expected.transportBindings()==null?null:expected.transportBindings().get(requested);
                result.put("requestedBindingAvailable",binding!=null);
                result.put("matchingRequestedBindings",binding==null?0:
                    actual.bindings().values().stream().filter(binding::equals).count());
                result.put("requestedTransportAvailable",transport!=null);
                result.put("matchingRequestedTransportBindings",transport==null || actual.transportBindings()==null?0:
                    actual.transportBindings().values().stream().filter(transport::equals).count());
            }
            var before=requested==null?null:expected.references().get(requested);
            var after=requested==null?null:actual.references().get(requested);
            result.put("requestedReferenceComparable",before!=null && after!=null);
            if(before!=null && after!=null) {
                result.put("referencePresenceChanged",before.present()!=after.present());
                result.put("referenceZoneChanged",!Objects.equals(before.zone(),after.zone()));
                result.put("referenceIncarnationChanged",before.incarnation()!=after.incarnation());
                result.put("referenceClassChanged",!Objects.equals(before.objectClass(),after.objectClass()));
                result.put("referenceSourceChanged",!Objects.equals(before.source(),after.source()));
            }
        }return result;
    }
    static void emit(Object value) {System.out.println(JSON.toJson(value));System.out.flush();}
    static final class RuntimeMismatch extends IOException {
        private static final long serialVersionUID=1L;
    }
    public static void main(String[] args) throws Exception {
        if((args.length!=4 && args.length!=5) || !args[3].equals("--trust-local-capture")
                || args.length==5 && !args[4].equals("--allow-runtime-mismatch")) throw new IllegalArgumentException("Trusted local captures only");
        boolean allowRuntimeMismatch=args.length==5;
        Path path=Path.of(args[0]);int repeats=Integer.parseInt(args[1]),millis=Integer.parseInt(args[2]);
        if(repeats<1 || repeats>20 || millis<1 || millis>300000) throw new IllegalArgumentException("Invalid replay bounds");
        org.apache.log4j.Logger.getRootLogger().setLevel(org.apache.log4j.Level.OFF);
        var input=new BufferedReader(new InputStreamReader(System.in,java.nio.charset.StandardCharsets.UTF_8));
        REPLAYING.set(true);ActionSearch.enable(true);
        try {
            for(int repeat=0;repeat<repeats;repeat++) {
                var bundle=read(path);
                boolean javaMatches=Objects.equals(bundle.javaRuntime,System.getProperty("java.runtime.version"))
                    && Objects.equals(bundle.javaVendor,System.getProperty("java.vendor"));
                if(!javaMatches && !allowRuntimeMismatch) throw new RuntimeMismatch();
                var root=bundle.restore();LAST.remove();
                if(bundle.paymentSignature!=null) {
                    long started=System.nanoTime();
                    var payment=ActionSearch.replayPaymentFailure(root,bundle.observer,bundle.paymentSignature,
                        bundle.paymentUnpaid,millis);
                    emit(EngineMain.map("type","result","repeat",repeat,"capturedFailure",bundle.failure,
                        "javaRuntimeMatchesCapture",javaMatches,"outcome",payment.get("outcome"),
                        "payment",payment,"wallMs",(System.nanoTime()-started)/1000000.));
                    continue;
                }
                SearchModel.WEIGHTS.set(bundle.weights);SearchModel.PRIORS.set(bundle.policyWeights);SearchModel.RESIDUAL.set(bundle.residual);
                SearchModel.PROOF_ONLY.set(bundle.proofOnly);ActionSearch.DEFER_LEAVES.set(bundle.deferLeaves);
                if(bundle.unified) SearchModel.POLICY.set((rows,deadline) -> {
                    int buckets=Integer.getInteger("mtg.ai.search.buckets."+bundle.slot,0);
                    if(buckets<2 || buckets>1048576) throw new IllegalArgumentException("Missing frozen scorer buckets");
                    emit(EngineMain.map("type","policy","slot",bundle.slot,"observations",
                        rows.stream().map(row -> SearchPolicyBridge.pack(row,buckets)).toList(),
                        "remainingMs",Math.max(0.,(deadline-System.nanoTime())/1000000.)));
                    try {
                        String line=input.readLine();if(line==null) throw new EOFException("Frozen scorer disconnected");
                        return SearchPolicyBridge.decode(JsonParser.parseString(line).getAsJsonObject(),
                            rows.stream().map(row -> ((List<?>)row.get("answers")).size()).toList());
                    } catch(IOException failure) {throw new IllegalStateException("Frozen scorer protocol failed");}
                });
                var budget=new ActionSearch.Budget(1,millis);budget.stablePriority=bundle.stablePriority;
                budget.stableStackIdentity=bundle.stableStack;budget.mergeUnchangedRollbacks=bundle.mergeRollbacks;
                long started=System.nanoTime();Object outcome=ActionSearch.replay(root,bundle.observer,bundle.path,bundle.depth,budget,bundle.seed,bundle.knowledge,bundle.belief);
                var failed=LAST.get();
                emit(EngineMain.map("type","result","repeat",repeat,"capturedFailure",bundle.failure,
                    "javaRuntimeMatchesCapture",javaMatches,
                    "outcome",outcome==null?"incomplete":outcome instanceof ActionSearch.Fork?"fork":"completed",
                    "mismatchReasons",budget.replayMismatchReasons,"mismatchDetails",budget.replayMismatchDetails,
                    "failures",budget.failures,"queryComparison",querySummary(bundle.expected,failed==null?null:failed.auditActual,bundle.requested),
                    "failedIndexChanged",failed!=null && bundle.failedIndex!=failed.cursor-root.prefix.size()-1,
                    "wallMs",(System.nanoTime()-started)/1000000.));
                SearchModel.POLICY.remove();SearchModel.LEAVES.remove();
            }
        } catch(Exception failure) {
            emit(EngineMain.map("type","error","errorClass",failure.getClass().getSimpleName()));
            throw failure;
        } finally {
            REPLAYING.remove();LAST.remove();ActionSearch.enable(false);SearchModel.POLICY.remove();SearchModel.LEAVES.remove();
            SearchModel.WEIGHTS.remove();SearchModel.PRIORS.remove();SearchModel.RESIDUAL.remove();
            SearchModel.PROOF_ONLY.remove();ActionSearch.DEFER_LEAVES.remove();
        }
    }
}
