package mtg.ai;

import java.io.Serializable;
import java.util.*;
import java.util.function.Supplier;
import mage.abilities.*;
import mage.abilities.costs.mana.ManaCost;
import mage.cards.*;
import mage.constants.*;
import mage.game.Game;
import mage.player.human.HumanPlayer;
import mage.player.human.PlayerResponse;
import mage.target.*;

/** Uses HumanPlayer's complete decision/payment implementation without networking. */
class DecisionPlayer extends HumanPlayer {
    record Context(UUID playerId, Ability ability, Target target, ManaCost unpaid, String purpose) implements Serializable {}
    private static final ThreadLocal<Deque<Context>> CONTEXT = ThreadLocal.withInitial(ArrayDeque::new);
    private static final ThreadLocal<UUID> BLOCKER = new ThreadLocal<>();
    static UUID selectedBlocker() { return BLOCKER.get(); }
    @Override protected void selectCombatGroup(UUID defender, UUID blocker, Game game) {
        BLOCKER.set(blocker);
        try { super.selectCombatGroup(defender,blocker,game); }
        finally { BLOCKER.remove(); }
    }
    static Context context() { return CONTEXT.get().peek(); }
    static boolean activating(UUID actor) {
        for(var context:CONTEXT.get()) {
            if(context.purpose().equals("priority")) break;
            if(context.playerId().equals(actor) && context.purpose().equals("activation")) return true;
        }
        return false;
    }
    static Context paymentContext(UUID actor) {
        for(var context:CONTEXT.get()) if(context.playerId().equals(actor) && context.unpaid()!=null
                && context.ability()!=null) return context;
        return null;
    }
    private <T> T within(Ability source, Target target, ManaCost unpaid, String purpose, Supplier<T> work) {
        return inContext(getId(),source,target,unpaid,purpose,work);
    }
    static <T> T inContext(UUID playerId,Ability source,Target target,ManaCost unpaid,String purpose,Supplier<T> work) {
        CONTEXT.get().push(new Context(playerId,source,target,unpaid,purpose));
        try { return work.get(); } finally { CONTEXT.get().pop(); }
    }
    DecisionPlayer(String name) {
        super(name, RangeOfInfluence.ALL, 2);
        configureDecisions();
    }
    protected DecisionPlayer(HumanPlayer source, PlayerResponse response) {
        super(source, response);
        configureDecisions();
    }
    private void configureDecisions() {
        var settings = mage.players.net.UserData.getDefaultUserDataView();
        settings.setManaPoolAutomatic(false);
        settings.setManaPoolAutomaticRestricted(false);
        settings.setAutoOrderTrigger(false);
        settings.setAutoTargetLevel(0);
        setUserData(settings);
    }
    DecisionPlayer(DecisionPlayer source) { super(source); }
    @Override public DecisionPlayer copy() { return new DecisionPlayer(this); }
    @Override protected boolean playAbility(ActivatedAbility ability,Game game) {
        return ActionSearch.stackBirth(game,ability,getId(),() -> super.playAbility(ability,game));
    }
    @Override public boolean triggerAbility(TriggeredAbility ability,Game game) {
        return ActionSearch.stackBirth(game,ability,getId(),() -> super.triggerAbility(ability,game));
    }
    @Override public boolean priority(Game g) {
        return ActionSearch.within(g,"priority",new ReplayFailureCapture.Operation("priority",getId(),null,null),
            () -> within(null,null,null,"priority", () -> super.priority(g)));
    }
    @Override public boolean putCardsOnTopOfLibrary(Cards cards,Game g,Ability source,boolean anyOrder) {
        var seen=SearchKnowledge.visible(g,getId());
        boolean result=super.putCardsOnTopOfLibrary(cards,g,source,anyOrder);
        if(result && cards!=null && g instanceof SearchDuel duel)
            duel.knowledge.rememberTop(g,getId(),cards,seen,anyOrder);
        return result;
    }
    @Override public void selectAttackers(Game g,UUID attacker) {
        ActionSearch.within(g,"attackers",new ReplayFailureCapture.Operation("attackers",getId(),null,null), () -> {super.selectAttackers(g,attacker);return null;});
    }
    @Override public void selectBlockers(Ability source,Game g,UUID defender) {
        ActionSearch.within(g,"blockers",new ReplayFailureCapture.Operation("blockers",getId(),source,defender), () -> {super.selectBlockers(source,g,defender);return null;});
    }
    @Override public TriggeredAbility chooseTriggeredAbility(List<TriggeredAbility> abilities,Game g) {
        return within(null,null,null,"trigger_order", () -> super.chooseTriggeredAbility(abilities,g));
    }
    @Override public int chooseReplacementEffect(Map<String,String> effects,Map<String,mage.MageObject> objects,Game g) {
        return within(null,null,null,"replacement_effect", () -> super.chooseReplacementEffect(effects,objects,g));
    }
    @Override public boolean chooseMulligan(Game g) {
        return ActionSearch.within(g,"mulligan",new ReplayFailureCapture.Operation("mulligan",getId(),null,null), () -> within(null,null,null,"mulligan", () -> super.chooseMulligan(g)));
    }
    @Override public boolean chooseUse(Outcome o,String m,String second,String yes,String no,Ability a,Game g) {
        return within(a,null,null,"optional_choice", () -> super.chooseUse(o,m,second,yes,no,a,g));
    }
    @Override public boolean choose(Outcome o,Target t,Ability a,Game g,Map<String,Serializable> options) {
        return within(a,t,null,"selection", () -> super.choose(o,t,a,g,options));
    }
    @Override public boolean chooseTarget(Outcome o,Target t,Ability a,Game g) {
        String purpose=a==null && o==Outcome.Discard && t instanceof mage.target.common.TargetCardInHand
            && SearchLondonMulligan.keepSize(g,getId())>=0?"opening_bottom":"selection";
        return within(a,t,null,purpose, () -> super.chooseTarget(o,t,a,g));
    }
    @Override public boolean choose(Outcome o,Cards c,TargetCard t,Ability a,Game g) {
        return within(a,t,null,"card_selection", () -> super.choose(o,c,t,a,g));
    }
    @Override public boolean chooseTarget(Outcome o,Cards c,TargetCard t,Ability a,Game g) {
        return within(a,t,null,"card_selection", () -> super.chooseTarget(o,c,t,a,g));
    }
    @Override public boolean chooseTargetAmount(Outcome o,TargetAmount t,Ability a,Game g) {
        return within(a,t,null,"target_amount", () -> super.chooseTargetAmount(o,t,a,g));
    }
    /** Same source eligibility used by HumanPlayer.playManaAbilities. */
    Set<UUID> paymentSourceIds(Ability paying, Game g) {
        if (paying.getAbilityType() == AbilityType.SPELL) {
            var spell = g.getStack().getSpell(paying.getSourceId());
            if (spell != null && !spell.isResolving()
                    && spell.getCurrentActivatingManaAbilitiesStep().name().equals("AFTER")) {
                return Set.of();
            }
        }
        return PaymentOptions.sources(g,id -> {
            var object = g.getObject(id);
            var zone = g.getState().getZone(id);
            return object != null && zone != null && !getUseableManaAbilities(object, zone, g).isEmpty();
        });
    }
    record PaymentMenu(Set<UUID> sources, List<String> types, boolean poolOnly) {}
    PaymentMenu paymentMenu(Ability ability, ManaCost unpaid, Game game) {
        var sources = paymentSourceIds(ability, game);
        var types = PaymentOptions.poolTypes(game, getId(), ability, unpaid);
        boolean poolOnly = sources.isEmpty() && game.getState().getSpecialActions().getControlledBy(getId(), true).isEmpty();
        if (poolOnly) types = PaymentOptions.completablePoolTypes(game, getId(), ability, unpaid, types);
        return new PaymentMenu(sources, types, poolOnly);
    }
    @Override public boolean playMana(Ability a,ManaCost unpaid,String text,Game g) {
        return within(a,null,unpaid,"mana_payment", () -> super.playMana(a,unpaid,text,g));
    }
    @Override public int getAmount(int min,int max,String text,Ability a,Game g) {
        return within(a,null,null,"amount", () -> super.getAmount(min,max,text,a,g));
    }
    @Override public int announceX(int min,int max,String text,Game g,Ability a,boolean mana) {
        int capped = XCostLimits.maximum(getId(),min,max,g,a,mana);
        return within(a,null,null,"variable_cost", () -> super.announceX(min,capped,text,g,a,mana));
    }
    @Override public Mode chooseMode(Modes m,Ability a,Game g) {
        return within(a,null,null,"mode", () -> super.chooseMode(m,a,g));
    }
    @Override public boolean activateAbility(ActivatedAbility a,Game g) {
        return within(a,null,null,"activation", () -> super.activateAbility(a,g));
    }
}
