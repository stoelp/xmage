package mtg.ai;

import com.google.gson.*;
import mage.abilities.Ability;
import mage.abilities.common.delayed.AtTheBeginOfNextEndStepDelayedTriggeredAbility;
import mage.abilities.effects.common.ExileTargetEffect;
import mage.cards.Card;
import mage.constants.Outcome;
import mage.constants.ColoredManaSymbol;
import mage.abilities.dynamicvalue.common.DevotionCount.IncreaseDevotionAbility;
import mage.game.Game;
import mage.game.events.PlayerQueryEvent;
import mage.game.stack.Spell;
import mage.target.targetpointer.FixedTarget;

import java.io.Serializable;
import java.util.*;

/** Compiled observer-local predicates. No replay, scoring, or legality calculation. */
final class PlanHints implements Serializable {
    private static final long serialVersionUID=1L;
    static final String KEY="planHints";
    private static final String SELF_PLAYER="\0self-player", OPPONENT_LAND="\0opponent-land";
    private static final String DUNGEON_ROOM_PROMPT="Choose which room to go to in";
    private static final List<String> KINDS=List.of("combo","pressure","control","value");
    private static final List<String> IMPACTS=List.of("setup","protect","payoff");
    private enum Query { PRIORITY, ATTACK, TARGET, NAME, CHOICE, CONFIRM }
    private enum Zone { HAND, BATTLEFIELD, GRAVEYARD, LIBRARY }
    private enum Top { EMPTY, OWN_DRAW, OWN_TRIGGER, OPPONENT_SPELL }
    private enum Selection { EFFECT, COST }
    private enum Special { TOP_CREATURE, NEXT_END_STEP_EXILE, SELECTED_END_STEP_EXILE, NAMED_IN_HAND, TARGET_PLAYER, LIBRARY_AT_MOST_DEVOTION, SELECTED_TAPPED, NAME_NOT_YET_SELECTED }
    private record Condition(Zone zone,Set<String> cards,Top top,String active,boolean absent,Special special) implements Serializable {}
    private record Rule(Zone zone,Set<String> source,String prompt,Selection selection,List<Condition> when,int code) implements Serializable {}

    private static <E extends Enum<E>> E tag(Class<E> type,JsonObject row,String key) {
        return Enum.valueOf(type,text(row.get(key)).toUpperCase(Locale.ROOT));
    }
    private static String text(JsonElement raw) {
        if(raw==null || !raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isString()) throw invalid();
        String value=raw.getAsString();
        if(value.isBlank() || value.length()>250) throw invalid();
        return value;
    }
    private static IllegalArgumentException invalid() {return new IllegalArgumentException("Invalid deck plan hint");}
    private static Set<String> names(JsonElement raw) {
        if(raw==null || !raw.isJsonArray() || raw.getAsJsonArray().isEmpty() || raw.getAsJsonArray().size()>64) throw invalid();
        Set<String> names=new HashSet<>();
        for(var name:raw.getAsJsonArray()) names.add(text(name));
        return Set.copyOf(names);
    }
    static PlanHints compile(JsonElement raw) {
        if(raw==null) return new PlanHints(Map.of());
        if(!raw.isJsonArray() || raw.getAsJsonArray().size()>128) throw invalid();
        Map<Query,Map<String,List<Rule>>> queries=new EnumMap<>(Query.class);
        for(var item:raw.getAsJsonArray()) {
            var row=item.getAsJsonObject();
            var query=tag(Query.class,row,"query");
            boolean label=query==Query.CHOICE || query==Query.CONFIRM;
            var answer=row.get("answer");
            boolean pass=query==Query.PRIORITY && answer instanceof JsonPrimitive p && p.isString() && p.getAsString().equals("pass");
            String specialTarget=query==Query.TARGET && answer instanceof JsonPrimitive p && p.isString()
                ?switch(p.getAsString()) {case "self" -> SELF_PLAYER;case "opponentLand" -> OPPONENT_LAND;default -> null;}:null;
            var keys=specialTarget!=null?Set.of(specialTarget):label || pass?Set.of(text(answer)):names(answer);
            String prompt=row.has("prompt")?text(row.get("prompt")):null;
            var source=row.has("source")?names(row.get("source")):Set.<String>of();
            if(label && prompt==null || (query==Query.TARGET || query==Query.NAME) && source.isEmpty()
                    || (!row.has("zone") && query==Query.PRIORITY && !pass)
                    || (row.has("zone") && !(query==Query.PRIORITY && !pass || query==Query.TARGET && specialTarget==null))) throw invalid();
            var zone=row.has("zone")?tag(Zone.class,row,"zone"):null;
            if(zone==Zone.LIBRARY && query!=Query.TARGET) throw invalid();
            if(query!=Query.TARGET && row.has("selection")) throw invalid();
            var selection=row.has("selection")?tag(Selection.class,row,"selection"):Selection.EFFECT;
            if(specialTarget!=null && selection!=Selection.EFFECT) throw invalid();
            int kind=KINDS.indexOf(text(row.get("kind"))),impact=IMPACTS.indexOf(text(row.get("impact")));
            if(kind<0 || impact<0) throw invalid();
            var when=row.getAsJsonArray("when");
            if(when==null || (when.isEmpty() && (query!=Query.TARGET || specialTarget!=null)) || when.size()>4) throw invalid();
            List<Condition> conditions=new ArrayList<>();
            for(var part:when) {
                var condition=part.getAsJsonObject();
                if(condition.keySet().equals(Set.of("card","zone"))
                        || condition.keySet().equals(Set.of("card","zone","absent"))) {
                    var absent=condition.get("absent");
                    if(absent!=null && (!(absent instanceof JsonPrimitive p) || !p.isBoolean() || !p.getAsBoolean()))
                        throw invalid();
                    var conditionZone=tag(Zone.class,condition,"zone");
                    if(conditionZone==Zone.LIBRARY) throw invalid();
                    conditions.add(new Condition(conditionZone,names(condition.get("card")),null,null,absent!=null,null));
                } else if(condition.keySet().equals(Set.of("topCreature"))) conditions.add(new Condition(
                        null,names(condition.get("topCreature")),null,null,false,Special.TOP_CREATURE));
                else if(condition.keySet().equals(Set.of("endStepExile"))
                        || condition.keySet().equals(Set.of("endStepExile","selected"))) {
                    var selected=condition.get("selected");
                    if(selected!=null && (query!=Query.TARGET || !(selected instanceof JsonPrimitive p)
                            || !p.isBoolean() || !p.getAsBoolean())) throw invalid();
                    conditions.add(new Condition(null,names(condition.get("endStepExile")),null,null,false,
                        selected==null?Special.NEXT_END_STEP_EXILE:Special.SELECTED_END_STEP_EXILE));
                } else if(condition.keySet().equals(Set.of("namedInHand"))) {
                    var inHand=condition.get("namedInHand");
                    if(query!=Query.NAME || !(inHand instanceof JsonPrimitive p) || !p.isBoolean() || !p.getAsBoolean()) throw invalid();
                    conditions.add(new Condition(null,null,null,null,false,Special.NAMED_IN_HAND));
                } else if(condition.keySet().equals(Set.of("targetPlayer"))) {
                    var side=text(condition.get("targetPlayer"));
                    if(query!=Query.NAME || !side.equals("self") && !side.equals("opponent")) throw invalid();
                    conditions.add(new Condition(null,null,null,side,false,Special.TARGET_PLAYER));
                } else if(condition.keySet().equals(Set.of("nameNotYetSelected"))) {
                    var first=condition.get("nameNotYetSelected");
                    if(query!=Query.TARGET || specialTarget!=null || !(first instanceof JsonPrimitive p)
                            || !p.isBoolean() || !p.getAsBoolean()) throw invalid();
                    conditions.add(new Condition(null,null,null,null,false,Special.NAME_NOT_YET_SELECTED));
                } else if(condition.keySet().equals(Set.of("selectedTapped"))) {
                    var tapped=condition.get("selectedTapped");
                    if(query!=Query.TARGET || !(tapped instanceof JsonPrimitive p) || !p.isBoolean() || !p.getAsBoolean()) throw invalid();
                    conditions.add(new Condition(null,null,null,null,false,Special.SELECTED_TAPPED));
                } else if(condition.keySet().equals(Set.of("libraryAtMostDevotion"))) {
                    var color=text(condition.get("libraryAtMostDevotion"));
                    if(query!=Query.PRIORITY || pass || zone!=Zone.HAND && zone!=Zone.GRAVEYARD
                            || !Set.of("W","U","B","R","G").contains(color)) throw invalid();
                    conditions.add(new Condition(null,null,null,color,false,Special.LIBRARY_AT_MOST_DEVOTION));
                } else if(condition.keySet().equals(Set.of("top"))) conditions.add(new Condition(
                        null,null,tag(Top.class,condition,"top"),null,false,null));
                else if(condition.keySet().equals(Set.of("active"))) {
                    String active=text(condition.get("active"));
                    if(!active.equals("self") && !active.equals("opponent")) throw invalid();
                    conditions.add(new Condition(null,null,null,active,false,null));
                } else throw invalid();
            }
            // Higher impact wins overlaps; a stable kind order breaks ties.
            var rule=new Rule(zone,source,prompt,selection,List.copyOf(conditions),1+impact*KINDS.size()+kind);
            var byAnswer=queries.computeIfAbsent(query,k -> new HashMap<>());
            for(String key:keys) byAnswer.computeIfAbsent(key,k -> new ArrayList<>()).add(rule);
        }
        queries.replaceAll((query,answers) -> {
            answers.replaceAll((key,rules) -> rules.stream().sorted(Comparator.comparingInt(Rule::code).reversed()).toList());
            return Map.copyOf(answers);
        });
        return new PlanHints(Map.copyOf(queries));
    }

    private final Map<Query,Map<String,List<Rule>>> queries;
    private PlanHints(Map<Query,Map<String,List<Rule>>> queries) {this.queries=queries;}

    private static Query query(PlayerQueryEvent e,DecisionPlayer.Context context) {
        return switch(e.getQueryType()) {
            case ASK -> Query.CONFIRM;
            case CHOOSE_CHOICE -> e.getChoice()==null?null:EngineMain.cardNaming(e)?Query.NAME:Query.CHOICE;
            case PICK_TARGET -> Query.TARGET;
            case SELECT -> e.getOptions()!=null && e.getOptions().containsKey("possibleAttackers")?Query.ATTACK:
                context!=null && context.purpose().equals("priority")?Query.PRIORITY:null;
            default -> null;
        };
    }

    /** Live prompts already contain their offered IDs. Search supplies its own menu with wire aliases resolved. */
    static void attach(DeckContext deck,Game game,PlayerQueryEvent event,DecisionPlayer.Context context,
                       Map<String,Object> decision,Map<String,Object> data,List<ActionSearch.Answer> menu) {
        if(deck==null || deck.hints.queries.isEmpty()) return;
        Query query=query(event,context);
        if(query==null) return;
        var rules=deck.hints.queries.get(query);
        if(rules==null) return;
        if(menu==null && query==Query.NAME) {
            // Naming menus may contain the entire card catalog. Only inspect the rule names.
            var offered=event.getChoice().getChoices();
            menu=rules.keySet().stream().sorted().filter(offered::contains)
                .map(name -> new ActionSearch.Answer("sendPlayerString",name)).toList();
        }
        if(menu==null) menu=liveMenu(query,event,decision,data);
        if(menu.isEmpty()) return;
        String prompt=query==Query.CHOICE || query==Query.NAME?event.getChoice().getMessage():event.getMessage();
        Ability ability=context==null?null:context.ability();
        boolean dungeon=(query==Query.CHOICE && event.getChoice().getHintType()==mage.choices.ChoiceHintType.CARD_DUNGEON)
            || query==Query.CONFIRM && DUNGEON_ROOM_PROMPT.equals(prompt);
        if((query==Query.NAME || dungeon) && ability==null && game instanceof SearchDuel duel) {
            var resolving=duel.resolvingAbility();
            if(resolving!=null && event.getPlayerId().equals(resolving.getControllerId())) ability=resolving;
        }
        if(query==Query.NAME && (ability==null || !event.getPlayerId().equals(ability.getControllerId()))) return;
        var target=query==Query.TARGET && context!=null?context.target():null;
        var facts=new Facts(game,event.getPlayerId(),ability,target);
        String source=ability==null?null:facts.name(ability.getSourceId(),false);
        // Spell and activation costs can offer cards from the same zone as the effect.
        var selection=target!=null && ability!=null && ability.getCosts().getTargets().stream().anyMatch(t -> t==target)
            ?Selection.COST:Selection.EFFECT;
        List<Map<String,Object>> matched=new ArrayList<>();
        for(var answer:menu) {
            UUID id=null;
            String key;
            if(query==Query.NAME && answer.action().equals("sendPlayerString") && answer.value() instanceof String text) {
                key=event.getChoice().getChoices().contains(text)?text:null;
            } else if(query==Query.CHOICE && answer.action().equals("sendPlayerString") && answer.value() instanceof String text) {
                key=event.getChoice().getKeyChoices().getOrDefault(text,text);
            } else if(query==Query.CONFIRM && answer.action().equals("sendPlayerBoolean") && answer.value() instanceof Boolean yes) {
                key=event.getOptions()!=null && event.getOptions().get(yes?"UI.left.btn.text":"UI.right.btn.text") instanceof String label?label:null;
            } else if(query==Query.PRIORITY && answer.action().equals("sendPlayerBoolean") && Boolean.FALSE.equals(answer.value())) {
                key="pass";
            } else if((query==Query.PRIORITY || query==Query.TARGET || query==Query.ATTACK) && answer.action().equals("sendPlayerUUID")) {
                id=UUID.fromString(answer.value().toString());
                key=query==Query.TARGET && event.getPlayerId().equals(id)?SELF_PLAYER:
                    facts.name(id,query==Query.TARGET && event.getCards()!=null && event.getCards().contains(id));
            } else continue;
            if(key==null) continue;
            var offeredId=id;
            var applicable=rules.getOrDefault(key,List.of());
            if(query==Query.TARGET && id!=null && rules.containsKey(OPPONENT_LAND) && facts.opponentLand(id)) {
                var merged=new ArrayList<>(applicable);
                merged.addAll(rules.get(OPPONENT_LAND));merged.sort(Comparator.comparingInt(Rule::code).reversed());
                applicable=merged;
            }
            for(var rule:applicable) {
                if(rule.selection!=selection || rule.prompt!=null && !rule.prompt.equals(prompt)
                        || !rule.source.isEmpty() && (source==null || !rule.source.contains(source))
                        || rule.zone!=null && !facts.inAnswerZone(rule.zone,id)) continue;
                if(rule.when.stream().allMatch(condition -> facts.matches(condition,offeredId,key))) {
                    matched.add(EngineMain.map("action",answer.action(),"value",answer.value(),"code",rule.code));
                    break;
                }
            }
        }
        if(!matched.isEmpty()) decision.put(KEY,matched);
    }

    private static List<ActionSearch.Answer> liveMenu(Query query,PlayerQueryEvent e,Map<String,Object> decision,Map<String,Object> data) {
        if(query==Query.CONFIRM) return List.of(new ActionSearch.Answer("sendPlayerBoolean",true),new ActionSearch.Answer("sendPlayerBoolean",false));
        if(query==Query.CHOICE) {
            var choice=e.getChoice();
            return (choice.getKeyChoices().isEmpty()?choice.getChoices():choice.getKeyChoices().keySet()).stream()
                .map(key -> new ActionSearch.Answer("sendPlayerString",key)).toList();
        }
        Object ids=null;
        if(query==Query.ATTACK && e.getOptions()!=null) ids=e.getOptions().get("possibleAttackers");
        if(query==Query.TARGET) ids=decision.get("legalTargetIds");
        if(query==Query.PRIORITY && data.get("gameView") instanceof Map<?,?> view
                && view.get("canPlayObjects") instanceof Map<?,?> playable && playable.get("objects") instanceof Map<?,?> objects)
            ids=objects.keySet();
        List<ActionSearch.Answer> menu=new ArrayList<>();
        if(query==Query.PRIORITY) menu.add(new ActionSearch.Answer("sendPlayerBoolean",false));
        if(ids instanceof Collection<?> offered)
            for(var id:offered) menu.add(new ActionSearch.Answer("sendPlayerUUID",id.toString()));
        return menu;
    }

    private static final class Facts {
        final Game game;
        final UUID actor;
        final Ability ability;
        final mage.target.Target target;
        final Map<Zone,Map<UUID,String>> zones=new EnumMap<>(Zone.class);
        final Map<Zone,Set<String>> names=new EnumMap<>(Zone.class);
        Set<UUID> endStepExiles;
        final Map<ColoredManaSymbol,Integer> devotion=new EnumMap<>(ColoredManaSymbol.class);
        Facts(Game game,UUID actor,Ability ability,mage.target.Target target) {
            this.game=game;this.actor=actor;this.ability=ability;this.target=target;
        }
        String name(UUID id,boolean shownInPicker) {
            if(id==null) return null;
            var object=game.getObject(id);
            if(object instanceof Card card) {
                var zone=game.getState().getZone(id);
                boolean own=actor.equals(card.getOwnerId());
                if(card.isFaceDown(game) || zone==mage.constants.Zone.HAND && !own
                        || zone==mage.constants.Zone.LIBRARY && !(own && shownInPicker)) return null;
            }
            return object==null?null:object.getName();
        }
        boolean inAnswerZone(Zone zone,UUID id) {
            // Names have already passed the search picker's visibility and ownership check.
            if(zone==Zone.LIBRARY) return id!=null && game.getState().getZone(id)==mage.constants.Zone.LIBRARY;
            return zone(zone).containsKey(id);
        }
        Map<UUID,String> zone(Zone zone) {
            return zones.computeIfAbsent(zone,z -> {
                Map<UUID,String> result=new HashMap<>();
                var cards=switch(z) {
                    case HAND -> game.getPlayer(actor).getHand().getCards(game);
                    case GRAVEYARD -> game.getPlayer(actor).getGraveyard().getCards(game);
                    case BATTLEFIELD -> game.getBattlefield().getAllActivePermanents(actor);
                    case LIBRARY -> throw invalid();
                };
                for(var card:cards) if(!card.isFaceDown(game)) result.put(card.getId(),card.getName());
                return result;
            });
        }
        Set<UUID> endStepExiles() {
            if(endStepExiles==null) {
                endStepExiles=new HashSet<>();
                var controlled=zone(Zone.BATTLEFIELD);
                for(var ability:game.getState().getDelayed()) {
                    if(!(ability instanceof AtTheBeginOfNextEndStepDelayedTriggeredAbility)
                            || !actor.equals(ability.getControllerId())) continue;
                    for(var effect:ability.getEffects()) {
                        if(effect instanceof ExileTargetEffect && effect.getTargetPointer() instanceof FixedTarget fixed) {
                            // FixedTarget checks the zone-change counter; a later copy or return is not marked.
                            UUID id=fixed.getFirst(game,ability);
                            if(id!=null && controlled.containsKey(id)) endStepExiles.add(id);
                        }
                    }
                }
            }
            return endStepExiles;
        }
        boolean opponentLand(UUID id) {
            var permanent=game.getPermanent(id);
            return permanent!=null && !permanent.isFaceDown(game) && permanent.isLand(game)
                && game.getOpponents(actor).contains(permanent.getControllerId());
        }
        boolean matches(Condition condition,UUID offeredId,String offeredName) {
            if(condition.special==Special.NAME_NOT_YET_SELECTED)
                return target!=null && target.getTargets().stream().noneMatch(id -> offeredName.equals(name(id,true)));
            if(condition.special==Special.SELECTED_TAPPED) {
                var permanent=offeredId==null?null:game.getPermanent(offeredId);
                return permanent!=null && permanent.isTapped();
            }
            if(condition.special==Special.LIBRARY_AT_MOST_DEVOTION) {
                var card=offeredId==null?null:game.getCard(offeredId);
                if(card==null || !card.isPermanent(game)) return false;
                var color=ColoredManaSymbol.valueOf(condition.active);
                int current=devotion.computeIfAbsent(color,symbol -> {
                    int count=0;
                    for(var permanent:game.getBattlefield().getAllActivePermanents(actor)) {
                        for(var mana:permanent.getManaCost()) if(mana.containsColor(symbol)) count++;
                        for(var ability:permanent.getAbilities(game)) if(ability instanceof IncreaseDevotionAbility) count++;
                    }
                    return count;
                });
                for(var mana:card.getManaCost()) if(mana.containsColor(color)) current++;
                return game.getPlayer(actor).getLibrary().size()<=current;
            }
            if(condition.special==Special.NAMED_IN_HAND)
                return names.computeIfAbsent(Zone.HAND,z -> new HashSet<>(zone(z).values())).contains(offeredName);
            if(condition.special==Special.TARGET_PLAYER) {
                var players=ability.getTargets().stream().flatMap(t -> t.getTargets().stream())
                    .filter(id -> game.getPlayer(id)!=null).distinct().limit(2).toList();
                return players.size()==1 && (condition.active.equals("self")?actor.equals(players.get(0)):
                    game.getOpponents(actor).contains(players.get(0)));
            }
            if(condition.zone!=null) return condition.absent==Collections.disjoint(condition.cards,
                names.computeIfAbsent(condition.zone,z -> new HashSet<>(zone(z).values())));
            if(condition.special==Special.SELECTED_END_STEP_EXILE)
                return offeredId!=null && endStepExiles().contains(offeredId)
                    && condition.cards.contains(zone(Zone.BATTLEFIELD).get(offeredId));
            if(condition.special==Special.NEXT_END_STEP_EXILE)
                return endStepExiles().stream().anyMatch(id -> condition.cards.contains(zone(Zone.BATTLEFIELD).get(id)));
            if(condition.special==Special.TOP_CREATURE) {
                Card topCreature=null;
                for(var card:game.getPlayer(actor).getGraveyard().getCards(game))
                    if(card.isCreature(game)) topCreature=card;
                return topCreature!=null && !topCreature.isFaceDown(game) && condition.cards.contains(topCreature.getName());
            }
            if(condition.active!=null) return game.getActivePlayerId()!=null
                    && condition.active.equals(actor.equals(game.getActivePlayerId())?"self":"opponent");
            var top=game.getStack().peek();
            if(condition.top==Top.EMPTY) return top==null;
            if(top==null) return false;
            boolean own=actor.equals(top.getControllerId());
            return switch(condition.top) {
                case OWN_DRAW -> own && top.getStackAbility().getEffects().stream().anyMatch(e -> e.getOutcome()==Outcome.DrawCard);
                case OWN_TRIGGER -> own && top.getStackAbility() instanceof mage.abilities.TriggeredAbility;
                case OPPONENT_SPELL -> !own && top instanceof Spell;
                case EMPTY -> false;
            };
        }
    }
}
