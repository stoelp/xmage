package mtg.ai;

import java.nio.charset.StandardCharsets;
import java.util.*;
import com.google.gson.Gson;
import mage.abilities.*;
import mage.game.Game;
import mage.game.events.ZoneChangeBatchEvent;
import mage.game.stack.*;

/** Provenance-bound stack occurrences. Unknown/copy/private origins retain native IDs. */
final class ReplayStackIdentity implements java.io.Serializable {
    private static final long serialVersionUID=1L;
    static final Gson JSON=new Gson();
    final ReplayIdentity identity;
    final Map<UUID,Birth> bindings=new HashMap<>();
    final Map<String,Integer> occurrences=new HashMap<>();
    final Deque<Birth> active=new ArrayDeque<>();
    boolean syncing;
    static final class Birth implements java.io.Serializable {
        private static final long serialVersionUID=1L;
        final Ability ability;final UUID actor,source,stable;
        List<ReplayIdentity.Witness> witnesses;
        final boolean trigger;
        Birth(Ability ability,UUID actor,UUID stable,List<ReplayIdentity.Witness> witnesses) {
            this.ability=ability;this.actor=actor;this.source=ability.getSourceId();this.stable=stable;
            // Choices made while paying/targeting also constrain who may use this identity.
            this.witnesses=witnesses;this.trigger=ability instanceof TriggeredAbility;
        }
    }
    ReplayStackIdentity(ReplayIdentity identity) {this.identity=identity;}
    Birth begin(Game game,Ability ability,UUID actor,String prefix,List<ReplayIdentity.Witness> witnesses) {
        if(!ability.isUsesStack() || ability.getSourceId()==null || ability.getOriginalId()==null) return null;
        var source=game.getObject(ability.getSourceId());
        if(source==null || source.getAbilities().stream().filter(a -> Objects.equals(a.getOriginalId(),ability.getOriginalId())
                && a.getClass()==ability.getClass() && a.getAbilityType()==ability.getAbilityType()).count()!=1) return null;
        if(identity.snapshot.getObject(source.getId())==null && !identity.current(game,source.getId())) return null;
        String original=identity.registeredOriginal(game,actor,ability,ability.getOriginalId());
        if(original==null) return null;
        Object event=List.of();
        if(ability instanceof TriggeredAbility trigger) {
            var triggerEvent=trigger.getTriggerEvent();
            if(triggerEvent!=null && triggerEvent.getClass()==ZoneChangeBatchEvent.class) {
                var batch=(ZoneChangeBatchEvent)triggerEvent;
                if(batch.getEvents().isEmpty() || batch.getEvents().size()>64
                        || batch.getData()!=null && !batch.getData().isEmpty()
                        || batch.getApprovingObject()!=null || !batch.getAppliedEffects().isEmpty()) return null;
                var members=new ArrayList<String>();
                for(var member:batch.getEvents()) {
                    var individual=trigger.copy();individual.setTriggerEvent(member);
                    String description=identity.triggerEvent(game,actor,individual);
                    if(description==null) return null;
                    members.add(description);
                }
                Collections.sort(members);event=Arrays.asList("public-zone-batch",batch.getFlag(),batch.getZone(),members);
            } else {
                event=identity.triggerEvent(game,actor,trigger);
                if(event==null) return null;
            }
        }
        String site=JSON.toJson(Arrays.asList(identity.object(ability.getSourceId()),
            game.getState().getZoneChangeCounter(ability.getSourceId()),original,ability.getClass().getName(),
            ability.getAbilityType(),actor,prefix,event));
        int ordinal=occurrences.merge(site,1,Integer::sum);
        UUID stable=UUID.nameUUIDFromBytes(("mtg-ai:stack:v1:"+site+":"+ordinal).getBytes(StandardCharsets.UTF_8));
        if(identity.snapshot.getObject(stable)!=null || game.getObject(stable)!=null || identity.wire.containsKey(stable)) return null;
        var birth=new Birth(ability,actor,stable,witnesses);active.push(birth);return birth;
    }
    void sync(Game game) {
        if(syncing) return;
        syncing=true;
        try {
            for(var birth:active) {
                var candidates=game.getStack().stream().filter(object -> object instanceof StackAbility stack && !stack.isCopy()
                    && !bindings.containsKey(object.getId()) && identity.snapshot.getStack().getStackObject(object.getId())==null
                    && object.getControllerId().equals(birth.actor)
                    && (object.getStackAbility()==birth.ability || birth.trigger
                        && object.getStackAbility().getId().equals(birth.ability.getId())
                        && object.getStackAbility().getOriginalId().equals(birth.ability.getOriginalId())
                        && Objects.equals(object.getSourceId(),birth.source))).toList();
                if(candidates.size()==1 && !identity.wire.containsKey(birth.stable)) {
                    var object=candidates.get(0);bindings.put(object.getId(),birth);identity.wire.put(birth.stable,object.getId());
                }
            }
        } finally {syncing=false;}
    }
    void end(Game game,Birth birth) {
        if(birth==null) return;
        sync(game);
        birth.witnesses=List.copyOf(birth.witnesses);
        if(active.pop()!=birth) throw new IllegalStateException("Stack birth nesting mismatch");
    }
    boolean current(Game game,UUID id) {
        sync(game);var birth=bindings.get(id);var object=game.getStack().getStackObject(id);
        return birth!=null && object instanceof StackAbility stack && !stack.isCopy()
            && Objects.equals(object.getSourceId(),birth.source) && Objects.equals(object.getControllerId(),birth.actor)
            && object.getStackAbility().getOriginalId().equals(birth.ability.getOriginalId());
    }
    UUID object(Game game,UUID actor,UUID id) {
        if(!current(game,id)) return id;
        var birth=bindings.get(id);var visible=ReplayIdentity.visible(game,actor);
        if(!visible.contains(birth.source) || birth.witnesses.stream().anyMatch(w -> !w.observers().contains(actor))) return id;
        if(identity.generated(birth.source) && identity.object(game,actor,birth.source).equals(birth.source)) return id;
        var ability=game.getStack().getStackObject(id).getStackAbility();
        if(!supportedTags(ability)) return id;
        return birth.stable;
    }
    static boolean supportedTags(Ability ability) {
        var tags=ability.getCostsTagMap();
        return tags==null || tags.entrySet().stream().allMatch(e -> e.getKey().equals("X") && e.getValue() instanceof Number);
    }
    static List<Object> targets(mage.target.Targets targets) {
        return targets.stream().map(target -> (Object)Arrays.asList(target.getClass().getName(),target.getZone(),
            target.getMinNumberOfTargets(),target.getMaxNumberOfTargets(),target.getTargetName(),target.isNotTarget(),
            target.getTargets().stream().map(id -> Arrays.asList(id,target.getTargetAmount(id))).toList())).toList();
    }
    static Object describe(Game game,StackObject object) {
        if(object instanceof Spell spell && spell.isFaceDown(game))
            return EngineMain.map("stackObject",true,"id",object.getId(),"controller",object.getControllerId(),"faceDown",true);
        Ability ability=object.getStackAbility();
        var modes=new ArrayList<Object>();
        for(var mode:ability.getModes().values()) modes.add(Arrays.asList(ability.getModes().getSelectedStats(mode.getId()),
            mode.getModeTag(),mode.getCost()==null?null:mode.getCost().getText(),targets(mode.getTargets())));
        Object tags=supportedTags(ability)?ability.getCostsTagMap():"opaque";
        return EngineMain.map("stackObject",true,"id",object.getId(),"source",object.getSourceId(),
            "controller",object.getControllerId(),"sourceZcc",ability.getStackMomentSourceZCC(),
            "class",ability.getClass().getName(),"type",ability.getAbilityType(),"original",ability.getOriginalId(),
            "rule",ability.getRule(),"mana",ability.getManaCosts().getText(),"toPay",ability.getManaCostsToPay().getText(),
            "payment",ViewJson.of(ability.getManaCostsToPay().getPayment()),"tags",tags,
            "costs",ability.getCosts().stream().map(c -> Arrays.asList(c.getClass().getName(),c.getText(),c.isPaid())).toList(),
            "targets",targets(ability.getTargets()),"costTargets",targets(ability.getCosts().getTargets()),"modes",modes);
    }
}
