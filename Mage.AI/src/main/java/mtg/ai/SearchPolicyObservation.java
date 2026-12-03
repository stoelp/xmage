package mtg.ai;

import java.util.*;
import mage.game.Game;
import mage.game.events.PlayerQueryEvent;
import mage.view.*;

/** Player-filtered DTOs, never Game/state serialization or sampled opposing hands. */
final class SearchPolicyObservation {
    static Map<String,Object> value(Game game,UUID observer) {
        return value(game,observer,true);
    }
    static Map<String,Object> value(Game game,UUID observer,boolean commitmentView) {
        var projected=!commitmentView && CompactSearchView.ENABLED?EngineMain.valueScoringView(game,observer):null;
        var row=EngineMain.map("kind","value","game",projected!=null?projected:
                EngineMain.playerViewFrozen(game,observer,commitmentView),
            "prompt",EngineMain.map("method","GAME_SELECT","message","Search value horizon",
                "engineDecision",EngineMain.map("schemaVersion",1,"observerId",observer,
                    "actorId",observer,"purpose","search_value","provenance","engine","visibility","player")),
            "answers",List.of());
        if(projected!=null) row=new LinkedHashMap<>(FrozenJson.freeze(CompactSearchView.observation(row)));
        DeckContext.attach(row,game,observer);
        return row;
    }
    static Map<String,Object> policy(Game game,PlayerQueryEvent event,List<ActionSearch.Answer> choices,
                                     Map<ActionSearch.Answer,ActionSearch.Answer> responses) {
        UUID actor=event.getPlayerId();
        if(!actor.equals(game.getPlayer(actor).getTurnControlledBy()))
            throw new ActionSearch.Cut("unsupported_search_control");
        String method=switch(event.getQueryType()) {
            case ASK -> "GAME_ASK";case SELECT -> "GAME_SELECT";
            case PLAY_MANA -> "GAME_PLAY_MANA";case PLAY_X_MANA -> "GAME_PLAY_XMANA";
            case PICK_TARGET -> "GAME_TARGET";
            case PICK_ABILITY,CHOOSE_ABILITY,CHOOSE_MODE -> "GAME_CHOOSE_ABILITY";
            case CHOOSE_CHOICE -> "GAME_CHOOSE_CHOICE";case CHOOSE_PILE -> "GAME_CHOOSE_PILE";
            case AMOUNT -> "GAME_GET_AMOUNT";case MULTI_AMOUNT -> "GAME_GET_MULTI_AMOUNT";
            default -> throw new ActionSearch.Cut("unsupported_policy_query");
        };
        var data=EngineMain.map("method",method,"message",event.getMessage(),
            "options",ViewJson.of(event.getOptions()),"required",event.isRequired(),"flag",event.isRequired(),
            "min",event.getMin(),"max",event.getMax(),"targets",ViewJson.of(event.getTargets()));
        CardsView cards=new CardsView();
        if(event.getCards()!=null) cards=new CardsView(game,event.getCards().getCards(game),actor,true);
        if(event.getPerms()!=null) for(var p:event.getPerms())
            cards.put(p.getId(),new PermanentView(p,game.getCard(p.getId()),actor,game));
        if(event.getAbilities()!=null) {
            cards=new CardsView(event.getAbilities(),game);
            data.put("engineAbilities",event.getAbilities().stream().map(a -> EngineMain.ability(game,a)).toList());
            if(method.equals("GAME_CHOOSE_ABILITY")) data.put("choices",ViewJson.of(new AbilityPickerView(
                new GameView(game.getState(),game,actor,null),null,event.getAbilities(),event.getMessage()).getChoices()));
        }
        if(event.getModes()!=null) data.put("choices",ViewJson.of(event.getModes()));
        data.put("cardsView1",ViewJson.of(cards));
        if(event.getChoice()!=null) data.put("choice",EngineMain.map("choices",event.getChoice().getChoices(),
            "keyChoices",event.getChoice().getKeyChoices(),"hintData",ViewJson.of(event.getChoice().getHintData()),
            "required",event.getChoice().isRequired()));
        if(event.getPile1()!=null) data.put("cardsView1",ViewJson.of(new CardsView(game,event.getPile1(),actor,true)));
        if(event.getPile2()!=null) data.put("cardsView2",ViewJson.of(new CardsView(game,event.getPile2(),actor,true)));
        if(event.getMessages()!=null) data.put("messages",ViewJson.of(event.getMessages()));
        var player=game.getPlayer(actor);
        var context=DecisionPlayer.context();
        if(context!=null && !context.playerId().equals(actor)) context=null;
        var source=context==null?null:context.ability();
        var sourceView=FrozenJson.freeze(EngineMain.ability(game,source));
        var decision=EngineMain.map("schemaVersion",1,"observerId",actor,"actorId",actor,
            "kind",event.getQueryType().name(),"purpose",context==null?"engine_choice":context.purpose(),
            "source",sourceView,"provenance","engine","visibility","player");
        if(source!=null) data.put("agentSource",sourceView);
        if(context!=null && context.target()!=null) {
            var target=context.target();
            decision.put("selection",EngineMain.map("zone",target.getZone(),"minimum",target.getMinNumberOfTargets(),
                "maximum",target.getMaxNumberOfTargets(),"selectedIds",target.getTargets(),"required",target.isRequired(),
                "notTarget",target.isNotTarget(),"requirementsSatisfied",target.isChosen(game),
                "belongsToEffectTargets",source!=null?source.getTargets().contains(target):null,
                "offeredIds",choices.stream().map(a -> responses.getOrDefault(a,a))
                    .filter(a -> a.action().equals("sendPlayerUUID")).map(a -> a.value()).toList()));
        }
        if(context!=null && context.unpaid()!=null) {
            var unpaid=context.unpaid();
            decision.put("remainingPayment",EngineMain.map("text",unpaid.getUnpaid().getText(),
                "mana",ViewJson.of(unpaid.getUnpaid().getMana()),"paid",ViewJson.of(unpaid.getPayment())));
            if(source!=null && method.equals("GAME_PLAY_MANA")) {
                Set<UUID> sources=player instanceof ActionSearch.SimPlayer sim?sim.paymentSources(game):
                    player instanceof DecisionPlayer live?live.paymentSourceIds(source,game):Set.of();
                decision.put("paymentOptions",EngineMain.map("sourceIds",sources,"playerId",actor,"provenance","engine",
                    "poolTypes",PaymentOptions.poolTypes(game,actor,source,unpaid)));
            }
        }
        if(context!=null && context.purpose().equals("mulligan")) decision.put("mulligan",EngineMain.map(
            "cardsIfKept",player.getHand().size(),"cardsAfterMulligan",game.mulliganDownTo(actor)));
        data.put("engineDecision",decision);
        // Regenerated object/ability UUIDs are wire aliases only. Match actual query
        // IDs during encoding, then retain the stable tree order on return.
        boolean playability=method.equals("GAME_SELECT") || method.equals("GAME_PLAY_MANA");
        var view=RichSearchFeatures.withQuery(game,EngineMain.playerViewFrozen(game,actor,playability),event,context,data);
        var wire=choices.stream().map(a -> responses.getOrDefault(a,a)).toList();
        var row=EngineMain.map("kind","policy","game",view,"prompt",data,
            "answers",wire.stream().map(ActionSearch.Answer::dto).toList());
        DeckContext.attach(row,game,actor);
        if(row.get(DeckContext.KEY) instanceof DeckContext deck) PlanHints.attach(deck,game,event,context,decision,data,wire);
        return row;
    }
}
