package mtg.ai;

import java.nio.charset.StandardCharsets;
import java.util.*;
import com.google.gson.Gson;
import mage.abilities.*;
import mage.game.Game;
import mage.game.events.GameEvent;
import mage.game.events.PlayerQueryEvent;
import mage.game.permanent.PermanentToken;

/** Operation-local occurrence identities. Never changes engine object IDs or legal menus. */
final class ReplayIdentity implements java.io.Serializable {
    private static final long serialVersionUID=1L;
    private static final Gson JSON=new Gson();
    final Game snapshot;
    boolean stackEnabled=true;
    final ReplayStackIdentity stack=new ReplayStackIdentity(this);
    final Map<UUID,UUID> canonical=new HashMap<>(),wire=new HashMap<>();
    final Map<UUID,Integer> incarnations=new HashMap<>();
    final Map<UUID,UUID> sources=new HashMap<>();
    final Map<UUID,Map<UUID,Integer>> bornOriginals=new HashMap<>();
    record QueryWitness(UUID actor,String purpose,boolean publicTarget) {}
    static QueryWitness queryWitness() {
        var context=DecisionPlayer.context();
        return context==null?null:new QueryWitness(context.playerId(),context.purpose(),
            context.target()!=null && !context.target().isNotTarget());
    }
    record Witness(Set<UUID> observers) implements java.io.Serializable {
        Witness {observers=Set.copyOf(observers);}
    }
    final Map<UUID,List<Witness>> histories=new HashMap<>();
    final Map<String,Integer> creations=new HashMap<>();
    final Set<UUID> observedCreations=new HashSet<>();
    record AbilityBirth(String key,UUID source,UUID controller,int incarnation,List<Witness> witnesses)
            implements java.io.Serializable {}
    Map<UUID,AbilityBirth> abilityBirths=new HashMap<>();
    private Set<UUID> preparedCopies=new HashSet<>();
    private record PreparedBirth(String context,List<Witness> witnesses) implements java.io.Serializable {}
    private Map<UUID,PreparedBirth> pendingPrepared;
    private void readObject(java.io.ObjectInputStream stream) throws java.io.IOException,ClassNotFoundException {
        stream.defaultReadObject();
        if(abilityBirths==null) abilityBirths=new HashMap<>();
        if(preparedCopies==null) preparedCopies=new HashSet<>();
    }
    ReplayIdentity(Game snapshot) {this.snapshot=snapshot;}

    // Freeze live replay transport before dispatch; the game owner may advance
    // its identity registries after cancellation while an engine copy unwinds.
    ReplayIdentity frozenCopy() {
        var copy=new ReplayIdentity(snapshot);copy.stackEnabled=stackEnabled;
        copy.canonical.putAll(canonical);copy.wire.putAll(wire);copy.incarnations.putAll(incarnations);
        copy.sources.putAll(sources);bornOriginals.forEach((key,value) -> copy.bornOriginals.put(key,Map.copyOf(value)));
        histories.forEach((key,value) -> copy.histories.put(key,List.copyOf(value)));
        copy.creations.putAll(creations);copy.observedCreations.addAll(observedCreations);
        copy.abilityBirths.putAll(abilityBirths); // Immutable births; null marks ambiguous registrations.
        copy.preparedCopies.addAll(preparedCopies);
        if(pendingPrepared!=null) copy.pendingPrepared=new LinkedHashMap<>(pendingPrepared);
        var births=new IdentityHashMap<ReplayStackIdentity.Birth,ReplayStackIdentity.Birth>();
        java.util.function.Function<ReplayStackIdentity.Birth,ReplayStackIdentity.Birth> freeze=birth ->
            births.computeIfAbsent(birth,b -> new ReplayStackIdentity.Birth(b.ability.copy(),b.actor,b.stable,List.copyOf(b.witnesses)));
        stack.bindings.forEach((key,value) -> copy.stack.bindings.put(key,freeze.apply(value)));
        for(var birth:stack.active) copy.stack.active.addLast(freeze.apply(birth));
        copy.stack.occurrences.putAll(stack.occurrences);return copy;
    }

    UUID object(UUID id) {return id==null?null:canonical.getOrDefault(id,id);}
    UUID live(UUID id) {return wire.get(id);}
    UUID object(Game game,UUID actor,UUID id) {
        if(stackEnabled && id!=null) {
            UUID stable=stack.object(game,actor,id);
            if(!stable.equals(id)) return stable;
        }
        if(!generated(id) || !current(game,id)) return id;
        var visible=visible(game,actor);
        return visible.contains(id) && visibleOrigin(id,actor,visible,new HashSet<>())?object(id):id;
    }
    private boolean visibleOrigin(UUID id,UUID actor,Set<UUID> visible,Set<UUID> seen) {
        return originStatus(id,actor,visible,seen).equals("validated");
    }
    private String originStatus(UUID id,UUID actor,Set<UUID> visible,Set<UUID> seen) {
        if(!seen.add(id)) return "cyclic_source";
        for(var witness:histories.getOrDefault(id,List.of()))
            if(!witness.observers().contains(actor)) return "private_history";
        UUID source=sources.get(id);
        if(source==null) return "unbound_source";
        if(!visible.contains(source)) return "hidden_source";
        return generated(source)?originStatus(source,actor,visible,seen):"validated";
    }
    // Fixed structural labels only: never emit identities or sampled menu data.
    Set<String> referenceDiagnostics(Game game,UUID actor,UUID reference,boolean alias) {
        var result=new LinkedHashSet<String>();result.add("reference:"+(alias?"canonical":"native"));
        UUID id=alias?live(reference):reference;
        if(id==null) {result.add("binding:unbound");return result;}
        result.add("binding:resolved");
        if(game.getPermanent(id)==null) {result.add("object:absent");return result;}
        result.add("object:present");
        if(!generated(id)) {result.add("creation:unbound");return result;}
        result.add("creation:bound");
        if(!current(game,id)) {result.add("incarnation:stale");return result;}
        result.add("incarnation:current");var visible=visible(game,actor);
        result.add("target:"+(visible.contains(id)?"visible":"hidden"));
        result.add("origin:"+originStatus(id,actor,visible,new HashSet<>()));
        return result;
    }
    boolean generated(UUID id) {return canonical.containsKey(id);}
    boolean preparedCopy(UUID id) {return preparedCopies.contains(id);}
    boolean current(Game game,UUID id) {
        if(stackEnabled && stack.current(game,id)) return true;
        if(preparedCopies.contains(id)) {
            return game.getState().getCopiedCard(id) instanceof mage.cards.PreparedSpellCopy copy
                && copy.getPreparedPermanent(game)!=null && Objects.equals(sources.get(id),copy.getPreparedPermanentId())
                && game.getState().getZone(id)==mage.constants.Zone.EXILED
                && game.getState().getZoneChangeCounter(id)==incarnations.get(id);
        }
        var permanent=game.getPermanent(id);
        return permanent!=null && permanent.isToken() && incarnations.containsKey(id)
            && permanent.getZoneChangeCounter(game)==incarnations.get(id);
    }
    Object view(Game game,UUID actor,Object value) {
        if(value instanceof UUID id) return object(game,actor,id);
        if(value instanceof String text && text.length()==36) {
            try {return object(game,actor,UUID.fromString(text)).toString();}
            catch(IllegalArgumentException notIdentifier) {return text;}
        }
        if(value instanceof Map<?,?> map) {
            var normalized=new LinkedHashMap<Object,Object>();
            map.forEach((key,item) -> {
                Object stable=view(game,actor,key);
                if(normalized.containsKey(stable)) throw new ActionSearch.Cut("ambiguous_object_identity");
                normalized.put(stable,view(game,actor,item));
            });
            if(Boolean.TRUE.equals(map.get("stackObject")) && map.get("id") instanceof UUID id
                    && !object(game,actor,id).equals(id)) {
                var object=game.getStack().getStackObject(id);
                if(object!=null) {
                    var ability=object.getStackAbility();
                    normalized.put("original",registeredOriginal(game,actor,ability,ability.getOriginalId()));
                }
            }
            return normalized;
        }
        if(value instanceof Collection<?> items) return items.stream().map(item -> view(game,actor,item)).toList();
        return value;
    }
    private boolean knownSource(UUID id) {
        return id!=null && (canonical.containsKey(id) || snapshot.getObject(id)!=null);
    }
    void created(Game game,GameEvent event) {created(game,event,"",List.of());}
    void created(Game game,GameEvent event,String context) {created(game,event,context,List.of());}
    void created(Game game,GameEvent event,String context,List<Witness> witnesses) {
        if(event.getType()!=GameEvent.EventType.CREATED_TOKEN || !knownSource(event.getSourceId())) return;
        if(generated(event.getSourceId()) && !current(game,event.getSourceId())) return;
        UUID id=event.getTargetId();
        if(id==null || snapshot.getObject(id)!=null || observedCreations.contains(id)) return;
        if(!(game.getPermanent(id) instanceof PermanentToken permanent)
                || !Objects.equals(permanent.getControllerId(),event.getPlayerId())) return;
        observedCreations.add(id);
        var token=permanent.getToken();
        // Source incarnation and creation order establish occurrence. The born
        // definition additionally rejects a changed token at the same site;
        // current counters/tapped state are not an object's identity.
        String site=JSON.toJson(List.of(object(event.getSourceId()),
            game.getState().getZoneChangeCounter(event.getSourceId()),event.getPlayerId(),context));
        int ordinal=creations.merge(site,1,Integer::sum);
        // Count every observed creation, even when its payload is unsupported.
        // Copy tokens can carry linked source-card/effect state outside their
        // printed definition. Without that provenance, do not bind by appearance.
        if(token.getCopySourceCard()!=null) return;
        var abilities=token.getAbilities().stream().map(a -> List.of(a.getClass().getName(),
            a.getAbilityType(),a.getZone(),a.getRule(),a.getManaCosts().getText(),a.getCosts().getText())).toList();
        String definition=JSON.toJson(List.of(token.getClass().getName(),token.getName(),token.getCardType(),
            token.getSubtype(game),token.getSuperType(),token.getColor().toString(),
            token.getPower().toString(),token.getToughness().toString(),abilities));
        UUID stable=UUID.nameUUIDFromBytes(("mtg-ai:created-token:v1:"+site+":"+ordinal+":"+definition)
            .getBytes(StandardCharsets.UTF_8));
        if(snapshot.getObject(stable)!=null || game.getObject(stable)!=null || wire.containsKey(stable)) return;
        canonical.put(id,stable);wire.put(stable,id);incarnations.put(id,permanent.getZoneChangeCounter(game));
        sources.put(id,event.getSourceId());histories.put(id,List.copyOf(witnesses));
        rememberOriginals(id,permanent.getAbilities());
    }
    void preparedCopy(Game game,UUID id,String context,List<Witness> witnesses) {
        if(id==null || !(game.getState().getCopiedCard(id) instanceof mage.cards.PreparedSpellCopy copy)) return;
        var parent=copy.getPreparedPermanentId();
        if(game.getPermanent(parent)!=null) {
            bindPreparedCopy(game,id,parent,context,witnesses);
            return;
        }
        // Enters-prepared installs the permission before the permanent is
        // published. Keep this birth's exact trace, not the later query's.
        if(pendingPrepared==null) pendingPrepared=new LinkedHashMap<>();
        pendingPrepared.putIfAbsent(id,new PreparedBirth(context,List.copyOf(witnesses)));
    }
    void bindPreparedCopies(Game game) {
        if(pendingPrepared==null) return;
        var entries=pendingPrepared.entrySet().iterator();
        while(entries.hasNext()) {
            var entry=entries.next();var id=entry.getKey();var birth=entry.getValue();
            if(game.getState().getCopiedCard(id) instanceof mage.cards.PreparedSpellCopy copy) {
                var parent=copy.getPreparedPermanentId();
                if(game.getPermanent(parent)==null) continue;
                bindPreparedCopy(game,id,parent,birth.context(),birth.witnesses());
            }
            entries.remove();
        }
        if(pendingPrepared.isEmpty()) pendingPrepared=null;
    }
    private void bindPreparedCopy(Game game,UUID id,UUID parent,String context,List<Witness> witnesses) {
        if(!knownSource(parent) || generated(parent) && !current(game,parent)
                || generated(id) || snapshot.getObject(id)!=null) return;
        if(!(game.getState().getCopiedCard(id) instanceof mage.cards.PreparedSpellCopy copy)
                || copy.isFaceDown(game) || game.getState().getZone(id)!=mage.constants.Zone.EXILED) return;
        var source=copy.getPreparedPermanent(game);
        if(source==null || source.isFaceDown(game)) return;
        // Observe the actual effect registration, including the exact engine
        // parent and occurrence. No scans or guessing among exile cards.
        var blueprint=source.getCopyFrom();
        if(blueprint instanceof mage.game.permanent.Permanent p) blueprint=p.getMainCard();
        else if(blueprint instanceof mage.cards.Card c) blueprint=c.getMainCard();
        else blueprint=source.getMainCard();
        if(!(blueprint instanceof mage.cards.PrepareCard prepare)) return;
        var spell=prepare.getSpellCard();
        var site=JSON.toJson(List.of("prepared-spell:v1",object(parent),source.getZoneChangeCounter(game),
            source.getControllerId(),blueprint.getClass().getName(),spell.getClass().getName(),copy.getName(),context));
        int ordinal=creations.merge(site,1,Integer::sum);
        UUID stable=UUID.nameUUIDFromBytes((site+":"+ordinal).getBytes(StandardCharsets.UTF_8));
        if(snapshot.getObject(stable)!=null || game.getObject(stable)!=null || wire.containsKey(stable)) return;
        preparedCopies.add(id);canonical.put(id,stable);wire.put(stable,id);
        incarnations.put(id,game.getState().getZoneChangeCounter(id));
        sources.put(id,parent);histories.put(id,List.copyOf(witnesses));
        rememberOriginals(id,copy.getAbilities());
    }
    private void rememberOriginals(UUID id,List<? extends Ability> registered) {
        var originals=new HashMap<UUID,Integer>();var ambiguous=new HashSet<UUID>();
        for(int i=0;i<registered.size();i++) {
            UUID original=registered.get(i).getOriginalId();
            if(original==null || originals.putIfAbsent(original,i)!=null) ambiguous.add(original);
        }
        ambiguous.forEach(originals::remove);bornOriginals.put(id,Map.copyOf(originals));
    }
    void delayedAbility(Game game,UUID id,Ability source,String context,List<Witness> witnesses) {
        // Reflexive triggers are instantiated during resolution, not registered
        // on their source card. Anchor the original at its actual registration,
        // never by matching later rule text or pending-menu position.
        if(source==null || source.getSourceId()==null || source.getOriginalId()==null
                || source.getControllerId()==null) return;
        var matches=game.getState().getDelayed().stream().filter(a -> a.getId().equals(id)).toList();
        if(matches.size()!=1 || matches.get(0).getClass()!=mage.abilities.common.delayed.ReflexiveTriggeredAbility.class) return;
        var ability=matches.get(0);
        String original=registeredOriginal(game,source.getControllerId(),source,source.getOriginalId());
        if(original==null || ability.getOriginalId()==null) return;
        String site=JSON.toJson(Arrays.asList("reflexive-birth:v1",object(source.getSourceId()),
            ability.getStackMomentSourceZCC(),source.getControllerId(),original,
            source.getClass().getName(),ActionSearch.selectionIdentity(source,game,source.getControllerId(),this),context));
        int ordinal=creations.merge(site,1,Integer::sum);
        String key=site+":"+ordinal;
        var birth=new AbilityBirth(key,ability.getSourceId(),ability.getControllerId(),
            ability.getStackMomentSourceZCC(),List.copyOf(witnesses));
        // Reusing an original for multiple registrations has no unique birth.
        if(abilityBirths.containsKey(ability.getOriginalId())) abilityBirths.put(ability.getOriginalId(),null);
        else abilityBirths.put(ability.getOriginalId(),birth);
    }
    String registeredOriginal(Game game,UUID actor,Ability ability,UUID original) {
        return registeredOriginal(game,actor,ability,original,false);
    }
    // Private path transport may use witnessed birth provenance without making
    // that provenance an observation or information-set key.
    String registeredOriginal(Game game,UUID actor,Ability ability,UUID original,boolean transport) {
        if(abilityBirths.containsKey(original)) {
            var birth=abilityBirths.get(original);
            if(birth==null || !Objects.equals(birth.source(),ability.getSourceId())
                    || !Objects.equals(birth.controller(),ability.getControllerId())
                    || birth.incarnation()!=ability.getStackMomentSourceZCC()
                    || !transport && (!visible(game,actor).contains(birth.source())
                        || birth.witnesses().stream().anyMatch(w -> !w.observers().contains(actor)))) return null;
            return birth.key();
        }
        UUID sourceKey=transport?object(ability.getSourceId()):object(game,actor,ability.getSourceId());
        if(Objects.equals(sourceKey,ability.getSourceId())) return original.toString();
        if(!current(game,ability.getSourceId())) return null;
        var source=game.getObject(ability.getSourceId());
        if(source==null) return null;
        Integer index=bornOriginals.getOrDefault(ability.getSourceId(),Map.of()).get(original);
        if(index==null || source.getAbilities().stream().filter(a -> original.equals(a.getOriginalId())).count()!=1)
            return null;
        // Only a definition position observed at birth is an anchor. A gained
        // ability added later at the same list index has no such provenance.
        return "created-registered:"+index;
    }
    static Set<UUID> visible(Game game,UUID actor) {
        var visible=SearchKnowledge.visible(game,actor);visible.addAll(game.getPlayers().keySet());
        for(var object:game.getStack()) {
            visible.add(object.getId());
            if(object instanceof mage.game.stack.Spell spell && !spell.isFaceDown(game)) visible.add(spell.getSourceId());
        }
        return visible;
    }
    private boolean visibleReference(Game game,UUID actor,UUID id,Set<UUID> visible) {
        return id==null || game.getPlayers().containsKey(id) || visible.contains(id);
    }
    private static boolean eventSchemaKnown(GameEvent event) {
        // Reject unknown schemas before reading any scalar fields. BatchEvent
        // headers deliberately throw: their values belong to individual events.
        if(event==null || event.getClass()!=GameEvent.class
                && event.getClass()!=mage.game.events.ZoneChangeEvent.class
                && event.getClass()!=mage.game.events.DrewCardEvent.class
                && event.getClass()!=mage.game.events.EntersTheBattlefieldEvent.class) return false;
        if(event.getData()!=null && !event.getData().isEmpty()
                || event.getApprovingObject()!=null || !event.getAppliedEffects().isEmpty()) return false;
        if(event.getClass()==mage.game.events.DrewCardEvent.class)
            return event.getType()==GameEvent.EventType.DREW_CARD;
        if(event.getClass()==mage.game.events.EntersTheBattlefieldEvent.class) {
            var entry=(mage.game.events.EntersTheBattlefieldEvent)event;
            return entry.getFromZone()!=null && entry.getTarget()!=null
                && Objects.equals(entry.getTargetId(),entry.getTarget().getId())
                && switch(entry.getType()) {
                    case ENTERS_THE_BATTLEFIELD,ENTERS_THE_BATTLEFIELD_SELF,
                        ENTERS_THE_BATTLEFIELD_CONTROL,ENTERS_THE_BATTLEFIELD_COPY -> true;
                    default -> false;
                };
        }
        if(event.getClass()==GameEvent.class)
            return switch(event.getType()) {
                case TAPPED,UNTAPPED,DECLARED_ATTACKERS,ATTACKER_DECLARED,DEFENDER_ATTACKED,
                    DECLARED_BLOCKERS,BLOCKER_DECLARED,UPKEEP_STEP_PRE,BEGIN_COMBAT_STEP_PRE,END_TURN_STEP_PRE -> true;
                default -> false;
            };
        if(event.getClass()==mage.game.events.ZoneChangeEvent.class) {
            var zone=(mage.game.events.ZoneChangeEvent)event;
            return zone.getFromZone()!=null && zone.getToZone()!=null
                && (zone.getFromZone().isPublicZone() || zone.getToZone().isPublicZone());
        }
        return false;
    }
    private static boolean publicEntry(Game game,mage.game.events.EntersTheBattlefieldEvent event) {
        var entered=event.getTarget();var current=game.getPermanent(event.getTargetId());
        return entered!=null && current!=null && !entered.isFaceDown(game) && !current.isFaceDown(game)
            && entered.getZoneChangeCounter(game)==current.getZoneChangeCounter(game);
    }
    static Witness witness(Game game,PlayerQueryEvent query,ActionSearch.Answer answer,
                           Map<ActionSearch.Answer,ActionSearch.Answer> responses) {
        return witness(game,query,answer,responses,queryWitness());
    }
    static Witness witness(Game game,PlayerQueryEvent query,ActionSearch.Answer answer,
                           Map<ActionSearch.Answer,ActionSearch.Answer> responses,QueryWitness context) {
        var actual=responses.getOrDefault(answer,answer);var references=new HashSet<UUID>();boolean opaque=true;
        if(actual.action().equals("sendPlayerUUID")) {
            UUID id=UUID.fromString(actual.value().toString());
            if(query.getAbilities()==null) {
                opaque=query.getQueryType()!=PlayerQueryEvent.QueryType.PICK_TARGET || context==null
                    || !context.actor().equals(query.getPlayerId()) || !context.publicTarget();
                references.add(id);
            } else {
                var matching=query.getAbilities().stream().filter(a -> a.getId().equals(id)).toList();
                if(matching.size()==1) {
                    var ability=matching.get(0);var source=game.getPermanent(ability.getSourceId());
                    opaque=source==null || source.isFaceDown(game);references.add(ability.getSourceId());
                    ability.getTargets().forEach(t -> references.addAll(t.getTargets()));
                    ability.getCosts().getTargets().forEach(t -> references.addAll(t.getTargets()));
                    for(var mode:ability.getModes().values()) mode.getTargets().forEach(t -> references.addAll(t.getTargets()));
                    if(ability instanceof TriggeredAbility triggered) {
                        var event=triggered.getTriggerEvent();boolean known=eventSchemaKnown(event);
                        if(known && event instanceof mage.game.events.EntersTheBattlefieldEvent entry)
                            known=publicEntry(game,entry);
                        opaque=opaque || !known || context==null || !context.actor().equals(query.getPlayerId())
                            || !context.purpose().equals("trigger_order");
                        if(known) {
                            references.add(event.getSourceId());references.add(event.getPlayerId());
                            // Draw count/order is public; the drawn card is not.
                            if(event.getClass()!=mage.game.events.DrewCardEvent.class) references.add(event.getTargetId());
                        }
                    }
                }
            }
        } else if(query.getQueryType()==PlayerQueryEvent.QueryType.SELECT && query.getAbilities()==null
                && actual.action().equals("sendPlayerBoolean") && Boolean.FALSE.equals(actual.value())
                && context!=null && context.actor().equals(query.getPlayerId())
                && context.purpose().equals("priority") && query.getOptions()!=null
                && !"PICK_ABILITY".equals(query.getOptions().get("queryType"))
                && !query.getOptions().containsKey("possibleAttackers") && !query.getOptions().containsKey("possibleBlockers")) opaque=false;
        else if(query.getQueryType()==PlayerQueryEvent.QueryType.PLAY_MANA && actual.action().equals("sendPlayerManaType")) opaque=false;
        references.remove(null);var observers=new HashSet<UUID>();observers.add(query.getPlayerId());
        if(!opaque) for(UUID actor:game.getPlayers().keySet())
            if(visible(game,actor).containsAll(references)) observers.add(actor);
        // Later reveals do not retroactively reveal a formerly secret choice.
        return new Witness(observers);
    }
    String triggerEvent(Game game,UUID actor,TriggeredAbility ability) {
        return triggerEvent(game,actor,ability,false);
    }
    // Internal replay transport only. Public event/information identities must
    // retain observer privacy even when a visible token has a known birth.
    private UUID eventReference(Game game,UUID actor,UUID id,boolean transport) {
        if(transport && id!=null && generated(id) && current(game,id)
                && game.getPermanent(id)!=null && game.getPermanent(id).isToken()
                && visible(game,actor).contains(id)) return object(id);
        return object(game,actor,id);
    }
    String triggerEvent(Game game,UUID actor,TriggeredAbility ability,boolean transport) {
        var event=ability.getTriggerEvent();
        if(!eventSchemaKnown(event)) return null;
        // Unknown event subclasses may carry unrepresented per-occurrence
        // payload. Only bind the complete public schemas handled here.
        Object detail=List.of();
        if(event instanceof mage.game.events.ZoneChangeEvent zone)
            detail=Arrays.asList(zone.getFromZone(),zone.getToZone(),zone.getOriginalToZone());
        else if(event.getClass()==mage.game.events.EntersTheBattlefieldEvent.class) {
            var entry=(mage.game.events.EntersTheBattlefieldEvent)event;
            if(!publicEntry(game,entry)) return null;
            // The event carries a Permanent, not just an ID. Bind its entry
            // incarnation, so a later return of the same card cannot substitute.
            detail=Arrays.asList(entry.getFromZone(),entry.getTarget().getZoneChangeCounter(game));
        } else if(event.getClass()==mage.game.events.DrewCardEvent.class) {
            // An exact registered source plus engine pending order anchors each
            // public draw occurrence. Never use the privately drawn card UUID.
            var source=game.getObject(ability.getSourceId());
            if(source==null || source.getAbilities().stream().filter(a ->
                    ability.getOriginalId().equals(a.getOriginalId()) && a.getClass()==ability.getClass()).count()!=1) return null;
            detail=Arrays.asList("public-draw",event.getSourceId()==null?null:
                game.getState().getZoneChangeCounter(event.getSourceId()));
        } else if(event.getClass()!=GameEvent.class) return null;
        UUID target=event.getClass()==mage.game.events.DrewCardEvent.class?null:event.getTargetId();
        var visible=visible(game,actor);
        // Hidden event/card identities must not split an actor's information
        // sets. Missing public provenance remains ambiguous, never guessed.
        if(!visibleReference(game,actor,event.getSourceId(),visible)
                || !visibleReference(game,actor,target,visible)
                || !visibleReference(game,actor,event.getPlayerId(),visible)) return null;
        return JSON.toJson(Arrays.asList(event.getClass().getName(),event.getType(),
            eventReference(game,actor,event.getSourceId(),transport),eventReference(game,actor,target,transport),
            event.getPlayerId(),event.getAmount(),event.getFlag(),event.getZone(),detail));
    }
    String pendingOccurrence(Game game,UUID actor,Ability ability) {
        return pendingOccurrence(game,actor,ability,false);
    }
    String pendingOccurrence(Game game,UUID actor,Ability ability,boolean transport) {
        if(!(ability instanceof TriggeredAbility triggered)) return null;
        var pending=game.getState().getTriggered(actor);
        var matches=pending.stream().filter(a -> a.getId().equals(ability.getId())).toList();
        if(matches.size()!=1 || !matches.get(0).getOriginalId().equals(ability.getOriginalId())
                || !Objects.equals(matches.get(0).getSourceId(),ability.getSourceId())) return null;
        var saved=snapshot.getState().getTriggered(actor).stream()
            .filter(a -> a.getId().equals(ability.getId()) && a.getOriginalId().equals(ability.getOriginalId())
                && Objects.equals(a.getSourceId(),ability.getSourceId())).toList();
        if(saved.size()==1) return "saved-pending:"+ability.getId();
        String event=triggerEvent(game,actor,triggered,transport);
        if(event==null) return null;
        int ordinal=0;
        for(var candidate:pending) {
            if(!Objects.equals(candidate.getSourceId(),ability.getSourceId())
                    || !candidate.getOriginalId().equals(ability.getOriginalId())
                    || candidate.getStackMomentSourceZCC()!=ability.getStackMomentSourceZCC()
                    || !Objects.equals(triggerEvent(game,actor,candidate,transport),event)) continue;
            if(candidate.getId().equals(ability.getId()))
                return "pending-event:"+ability.getStackMomentSourceZCC()+":"+event+":"+ordinal;
            ordinal++;
        }
        return null;
    }
}
