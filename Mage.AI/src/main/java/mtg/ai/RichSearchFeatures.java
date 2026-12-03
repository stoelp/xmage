package mtg.ai;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import mage.MageObject;
import mage.abilities.Ability;
import mage.abilities.TriggeredAbility;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.permanent.Permanent;
import mage.watchers.Watchers;
import mage.watchers.common.*;

/** Structured MageZero-style features; all object lookups are gated by the player view. */
final class RichSearchFeatures {
    static final String KEY="richSearchFeatures";
    static final Set<UUID> ENABLED=ConcurrentHashMap.newKeySet();
    private static final int STATE_LIMIT=3072,ACTION_LIMIT=256;
    private static final String[] COLORS={"white","blue","black","red","green","colorless","any"};
    private record Visible(String zone,Map<?,?> view) {}
    private final Map<String,Visible> visible=new LinkedHashMap<>();
    private final Map<String,List<String>> actions=new LinkedHashMap<>();
    private final List<String> state=new ArrayList<>();
    private final TextView text=new TextView();

    private static final class TextView {
        final List<String> state=new ArrayList<>();
        final Map<Object,Object> actions=new LinkedHashMap<>();
        void card(String key,String zone,Object rules) {
            var tokens=RulesTextFeatures.card(rules);
            if(!tokens.isEmpty()) actions.put(key,tokens);
            for(String token:tokens) state.add(zone+"."+token);
        }
        void query(Map<?,?> original,Map<String,Object> prompt) {
            actions.putAll(map(original.get("fullTextActions")));
            var source=map(map(prompt.get("engineDecision")).get("source"));
            if(actions.containsKey(Objects.toString(source.get("sourceId"),"")))
                for(String feature:RulesTextFeatures.card(source.get("rules"))) state.add("query."+feature);
            for(Object value:items(prompt.get("engineAbilities"))) {
                var ability=map(value);var id=id(ability.get("id"));
                if(id!=null && actions.containsKey(Objects.toString(ability.get("sourceId"),""))) {
                    var tokens=RulesTextFeatures.card(ability.get("rules"));
                    if(!tokens.isEmpty()) actions.put(id.toString(),tokens);
                }
            }
            for(Object value:items(original.get("fullTextState"))) if(value instanceof String s) state.add(s);
        }
        void put(Map<String,Object> result) {result.put("fullTextState",state);result.put("fullTextActions",actions);}
    }

    private static void token(List<String> out,String key,Object value) {
        if(value instanceof String || value instanceof Number || value instanceof Boolean || value instanceof Enum<?>)
            out.add(key+":"+(value instanceof Enum<?> e?e.name():value));
    }
    private static Map<?,?> map(Object value) {return value instanceof Map<?,?> m?m:Map.of();}
    private static Collection<?> items(Object value) {
        return value instanceof Map<?,?> m?m.values():value instanceof Collection<?> c?c:List.of();
    }
    private static List<String> limited(List<String> tokens,int limit) {
        return List.copyOf(tokens.subList(0,Math.min(tokens.size(),limit)));
    }
    private static UUID id(Object value) {
        if(value instanceof UUID uuid) return uuid;
        if(value instanceof String s) try {return UUID.fromString(s);} catch(IllegalArgumentException ignored) {}
        return null;
    }
    private static boolean known(Map<?,?> card) {
        return !Boolean.TRUE.equals(card.get("faceDown")) && !Boolean.FALSE.equals(card.get("detailsKnown"));
    }
    private void cards(String zone,Object records) {
        if(records instanceof Map<?,?> m) m.forEach((key,value) -> card(zone,key,value));
        else for(Object value:items(records)) card(zone,null,value);
    }
    private void card(String zone,Object key,Object raw) {
        var card=map(raw);UUID id=id(card.containsKey("id")?card.get("id"):key);
        if(id!=null) visible.putIfAbsent(id.toString(),new Visible(zone,card));
    }
    private String relation(Object key) {
        var card=visible.get(Objects.toString(key,""));
        if(card==null) return "unknown";
        Object name=known(card.view())?card.view().get("name"):null;
        return name instanceof String s?card.zone()+"/"+s:card.zone();
    }
    private void publish(String zone,List<String> tokens) {
        for(String token:tokens) {
            if(state.size()==STATE_LIMIT) return;
            state.add(zone+"."+token);
        }
    }
    private static void counters(List<String> out,Object raw) {
        for(Object value:items(raw)) {
            var counter=map(value);
            if(counter.get("name") instanceof String name) token(out,"counter."+name,counter.get("count"));
        }
    }
    private void ability(Game game,List<String> out,Ability ability,boolean activeMode,boolean payment) {
        int start=out.size();
        token(out,"ability.kind",ability.getAbilityType());token(out,"ability.zone",ability.getZone());
        token(out,"ability.mana",ability.isManaAbility());
        var mana=payment?ability.getManaCostsToPay():ability.getManaCosts();
        token(out,"ability.manaValue",mana.manaValue());
        for(var cost:mana) token(out,"ability.manaCost",cost.getText());
        for(var cost:ability.getCosts()) {
            token(out,"ability.costKind",cost.getClass().getSimpleName());
            if(payment) token(out,"ability.costPaid",cost.isPaid());
        }
        if(ability instanceof TriggeredAbility trigger) {
            if(trigger.getTriggerEvent()!=null) token(out,"ability.triggerEvent",trigger.getTriggerEvent().getType());
            token(out,"ability.reachedLimit",!trigger.checkTriggeredLimit(game));
            token(out,"ability.used",trigger.checkUsedAlready(game));
        }
        for(var watcher:ability.getWatchers()) if(watcher.conditionMet())
            token(out,"ability.watcher",watcher.getClass().getSimpleName());
        var modes=ability.getModes();var mode=modes.getMode();
        var selectedModes=modes.getSelectedModes();
        for(var candidate:modes.values()) {
            if(activeMode && (selectedModes!=null && !selectedModes.isEmpty()?
                    !selectedModes.contains(candidate.getId()):mode!=null && !mode.getId().equals(candidate.getId()))) continue;
            for(var effect:candidate.getEffects()) {
                token(out,"ability.effectKind",effect.getEffectType());
                token(out,"ability.effectOutcome",effect.getOutcome());
                token(out,"ability.effectClass",effect.getClass().getSimpleName());
            }
            for(var target:candidate.getTargets()) {
                token(out,"ability.targetKind",target.getClass().getSimpleName());
                token(out,"ability.targetZone",target.getZone());
                token(out,"ability.targetMin",target.getMinNumberOfTargets());
                token(out,"ability.targetMax",target.getMaxNumberOfTargets());
                if(payment) for(UUID selected:target.getTargets()) token(out,"ability.target",relation(selected));
            }
        }
        if(ability.getId()!=null) actions.putIfAbsent(ability.getId().toString(),limited(out.subList(start,out.size()),ACTION_LIMIT));
    }
    private void describe(Game game,String key,Visible entry) {
        var view=entry.view();var out=new ArrayList<String>();
        token(out,"faceDown",view.get("faceDown"));
        if(known(view)) {
            token(out,"name",view.get("name"));
            for(String field:List.of("manaCostLeftStr","manaCostRightStr"))
                for(Object symbol:items(view.get(field))) token(out,field,symbol);
            for(String color:COLORS) token(out,"color."+color,map(view.get("color")).get(color));
            counters(out,view.get("counters"));
            text.card(key,entry.zone(),view.get("rules"));
        }
        // A visible shell is enough for public relationships, but never read
        // a face-down object's Card or its hidden printed characteristics.
        for(Object attachment:items(view.get("attachments"))) token(out,"attachment",relation(attachment));
        if(view.get("attachedTo")!=null) token(out,"attachedTo",relation(view.get("attachedTo")));
        if(known(view) && (view.get("name") instanceof String || view.containsKey("cardTypes"))) {
            UUID uuid=UUID.fromString(key);
            MageObject object=game.getPermanent(uuid);
            if(object==null && !entry.zone().equals("stack")) object=game.getCard(uuid);
            if(object!=null) for(var ability:object instanceof mage.cards.Card c?c.getAbilities(game):object.getAbilities())
                ability(game,out,ability,false,false);
            if(object instanceof Permanent p) {
                token(out,"flipped",p.isFlipped());token(out,"harnessed",p.isHarnessed());token(out,"solved",p.isSolved());
                token(out,"suspected",p.isSuspected());token(out,"ringBearer",p.isRingBearer());token(out,"renowned",p.isRenowned());
                token(out,"monstrous",p.isMonstrous());token(out,"cloaked",p.isCloaked());token(out,"disguised",p.isDisguised());
                token(out,"morphed",p.isMorphed());token(out,"leftDoor",p.isLeftDoorUnlocked());token(out,"rightDoor",p.isRightDoorUnlocked());
                if(p.getPairedMOR()!=null) token(out,"paired",relation(p.getPairedMOR().getSourceId()));
                if(p.getImprinted()!=null) for(UUID imprinted:p.getImprinted()) token(out,"imprinted",relation(imprinted));
                UUID exile=mage.util.CardUtil.getExileZoneId(game,p.getId(),p.getZoneChangeCounter(game));
                var group=game.getExile().getExileZone(exile);
                if(group!=null) for(UUID card:group) if(visible.containsKey(card.toString())) token(out,"linkedExile",relation(card));
            }
        }
        publish(entry.zone(),out);actions.putIfAbsent(key,limited(out,ACTION_LIMIT));
    }
    private void player(Game game,UUID observer,Map<?,?> view,Watchers watchers) {
        String side=Boolean.TRUE.equals(view.get("controlled"))?"own":"opp";
        var out=new ArrayList<String>();
        for(String color:COLORS) token(out,"pool."+color,map(view.get("manaPool")).get(color));
        counters(out,view.get("counters"));
        for(String flag:List.of("hasPriority","monarch","initiative")) token(out,flag,view.get(flag));
        UUID id=id(view.get("playerId"));
        if(id!=null) {
            var player=game.getPlayer(id);
            if(observer.equals(id) && player!=null) {
                token(out,"canPlayLand",player.canPlayLand());token(out,"payManaMode",player.isInPayManaMode());
                for(var mana:player.getManaPool().getConditionalMana()) {
                    token(out,"conditionalMana.white",mana.getWhite());token(out,"conditionalMana.blue",mana.getBlue());
                    token(out,"conditionalMana.black",mana.getBlack());token(out,"conditionalMana.red",mana.getRed());
                    token(out,"conditionalMana.green",mana.getGreen());token(out,"conditionalMana.colorless",mana.getColorless());
                    for(var condition:mana.getConditions()) token(out,"conditionalMana.kind",condition.getClass().getSimpleName());
                }
            }
            if(watchers.getOrDefault("SpellsCastWatcher",null) instanceof SpellsCastWatcher cast)
                token(out,"spellsThisTurn",cast.getSpellsCastThisTurn(id).size());
            if(watchers.getOrDefault("PlayerGainedLifeWatcher",null) instanceof PlayerGainedLifeWatcher gain)
                token(out,"lifeGained",gain.getLifeGained(id));
            if(watchers.getOrDefault("PlayerLostLifeWatcher",null) instanceof PlayerLostLifeWatcher loss)
                token(out,"lifeLost",loss.getLifeLost(id));
            if(watchers.getOrDefault("CreatedTokenWatcher",null) instanceof CreatedTokenWatcher)
                token(out,"tokensCreated",CreatedTokenWatcher.getPlayerCount(id,game));
            visible.putIfAbsent(id.toString(),new Visible(side+".player",Map.of()));
        }
        for(String zone:List.of("battlefield","graveyard","exile","commandList")) cards(side+"."+zone,view.get(zone));
        publish(side,out);
    }
    static Map<String,Object> capture(Game game,UUID observer,Map<String,Object> view,Watchers watchers) {
        var rich=new RichSearchFeatures();
        if(game.hasDayNight()) token(rich.state,"day",game.checkDayNight(true));
        for(Object player:items(view.get("players"))) rich.player(game,observer,map(player),watchers);
        for(String zone:List.of("myHand","stack","myHelperEmblems")) rich.cards(zone,view.get(zone));
        for(String zone:List.of("exiles","revealed","lookedAt","companion"))
            for(Object group:items(view.get(zone))) rich.cards(zone,map(group).get("cards"));
        rich.visible.forEach((id,card) -> rich.describe(game,id,card));
        int depth=0;
        for(var object:game.getStack()) {
            var entry=rich.visible.get(object.getId().toString());var out=new ArrayList<String>();
            token(out,"depth",depth++);
            if(entry!=null && known(entry.view())) {
                token(out,"own",observer.equals(object.getControllerId()));
                var a=object.getStackAbility();
                if(a!=null) {
                    rich.ability(game,out,a,true,true);
                    token(out,"x",mage.util.CardUtil.getSourceCostsTagX(game,a,0));
                    token(out,"kicks",mage.abilities.keyword.KickerAbility.getKickedCounter(game,a));
                    var tags=mage.util.CardUtil.getSourceCostsTagsMap(game,a);
                    if(tags!=null) new TreeMap<>(tags).forEach((key,value) -> {
                        // Keep symbolic tags; never turn tag payload text or object IDs into features.
                        if(key.matches("[A-Za-z_][A-Za-z_0-9]{0,47}"))
                            token(out,"costTag."+key,value instanceof Integer?value:1);
                    });
                }
                rich.actions.put(object.getId().toString(),limited(out,ACTION_LIMIT));
            }
            rich.publish("stack",out);
        }
        for(Object raw:items(view.get("combat"))) {
            var group=map(raw);var out=new ArrayList<String>();
            token(out,"blocked",group.get("isBlocked"));token(out,"defender",rich.relation(group.get("defenderId")));
            for(String role:List.of("attackers","blockers")) for(Object card:items(group.get(role)))
                token(out,role,rich.relation(map(card).get("id")));
            rich.publish("combat",out);
        }
        var result=EngineMain.map("state",rich.state,"actions",rich.actions);
        rich.text.put(result);
        return result;
    }
    static Map<String,Object> withQuery(Game game,Map<String,Object> view,mage.game.events.PlayerQueryEvent event,
                                        DecisionPlayer.Context context,Map<String,Object> prompt) {
        if(!(view.get(KEY) instanceof Map<?,?> original)) return view;
        var rich=new RichSearchFeatures();
        token(rich.state,"query.kind",event.getQueryType());
        token(rich.state,"query.required",event.isRequired());
        token(rich.state,"query.min",event.getMin());token(rich.state,"query.max",event.getMax());
        if(context!=null) {
            token(rich.state,"query.purpose",context.purpose());
            if(context.ability()!=null) rich.ability(game,rich.state,context.ability(),true,false);
            if(context.target()!=null) {
                token(rich.state,"query.zone",context.target().getZone());
                token(rich.state,"query.selected",context.target().getTargets().size());
            }
            if(context.unpaid()!=null) token(rich.state,"query.unpaidMana",context.unpaid().getUnpaid().getText());
        }
        if(event.getAbilities()!=null) for(var ability:event.getAbilities()) {
            var details=new ArrayList<String>();rich.ability(game,details,ability,false,false);
        }
        // Put the prompt first so a large board cannot crowd it out.
        for(Object value:items(original.get("state"))) if(value instanceof String s) rich.state.add(s);
        // Overlay queried abilities: these can have fresh IDs or modified costs.
        var merged=new LinkedHashMap<Object,Object>();merged.putAll(map(original.get("actions")));merged.putAll(rich.actions);
        var result=new LinkedHashMap<>(view);
        var features=EngineMain.map("state",limited(rich.state,STATE_LIMIT),"actions",merged);
        rich.text.query(original,prompt);
        if(event.getModes()!=null) event.getModes().forEach((id,label) ->
            rich.text.actions.put(id.toString(),RulesTextFeatures.card(List.of(label))));
        rich.text.put(features);
        result.put(KEY,features);
        return result;
    }
}
