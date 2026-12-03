package mtg.ai;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import mage.Mana;
import mage.abilities.Ability;
import mage.abilities.ActivatedAbilityImpl;
import mage.abilities.Mode;
import mage.abilities.common.SimpleStaticAbility;
import mage.abilities.costs.common.TapSourceCost;
import mage.abilities.effects.common.CantActivateAbilitiesOfPermanentTypesEffect;
import mage.abilities.effects.mana.BasicManaEffect;
import mage.abilities.effects.mana.AddManaOfAnyColorEffect;
import mage.abilities.mana.*;
import mage.cards.CardImpl;
import mage.cards.CardWithSpellOption;
import mage.cards.DoubleFacedCard;
import mage.constants.RangeOfInfluence;
import mage.constants.TimingRule;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.GameState;
import mage.game.events.GameEvent.EventType;
import mage.game.permanent.PermanentCard;
import mage.game.permanent.PermanentToken;
import mage.players.Player;
import mage.util.CopyOnReadMap;
import mage.watchers.WatcherEvents;
import mage.watchers.Watchers;
import mage.watchers.common.BloodthirstWatcher;
import mage.watchers.common.CardsDrawnDuringDrawStepWatcher;
import mage.watchers.common.CastFromHandWatcher;
import mage.watchers.common.CompletedDungeonWatcher;
import mage.watchers.common.PlayerDamagedBySourceWatcher;
import mage.watchers.common.PermanentWasCastWatcher;
import mage.watchers.common.RevoltWatcher;

/** The event-free subset of XMage's initial playable mana calculation. */
final class FixedManaOptions {
    private static final Set<Class<?>> FIXED_ABILITIES=Set.of(WhiteManaAbility.class,BlueManaAbility.class,
        BlackManaAbility.class,RedManaAbility.class,GreenManaAbility.class,ColorlessManaAbility.class,
        SimpleManaAbility.class);
    // Pinned engine fields not exposed by the public API. Missing fields disable the shortcut.
    private static final Field CONDITION=field(ActivatedAbilityImpl.class,"condition");
    private static final Field AMOUNT=field(BasicManaEffect.class,"netAmount");
    private static final Field ANY_COLOR_AMOUNT=field(AddManaOfAnyColorEffect.class,"netAmount");
    private static final Field PREDICTABLE=field(SimpleManaAbility.class,"predictable");
    private static final Field WATCHERS=field(GameState.class,"watchers");
    private static final Field WATCHER_MAP=field(Watchers.class,"watchers");
    private static final boolean PROFILE_BLOCKERS="1".equals(System.getenv("MTG_AI_SEARCH_PROFILE_THREADS"));
    private static final ClassValue<Boolean> WATCHES_MANA=new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            // On these events CastFromHandWatcher only expires its private cache.
            // Stock checks source eligibility before emitting any projected mana
            // events. The remaining admitted callbacks cannot consume that cache
            // during mana production, and no projection state escapes to gameplay.
            if(type==CastFromHandWatcher.class) return false;
            var events=type.getDeclaredAnnotation(WatcherEvents.class);
            // These unannotated engine watchers explicitly ignore mana events.
            if(events==null) return type!=BloodthirstWatcher.class && type!=PlayerDamagedBySourceWatcher.class
                && type!=CardsDrawnDuringDrawStepWatcher.class && type!=RevoltWatcher.class
                && type!=PermanentWasCastWatcher.class && !type.getName().equals("mage.cards.c.CavernOfSoulsWatcher")
                && type!=CompletedDungeonWatcher.class && !type.getName().equals("mage.cards.v.VeilOfSummerWatcher")
                && !type.getName().equals("mage.cards.d.DeafeningSilenceWatcher");
            for(var event:events.value())
                if(event==EventType.MANA_ADDED || event==EventType.TAPPED_FOR_MANA) return true;
            return false;
        }
    };
    private static final ClassValue<Boolean> STANDARD_HAND_CARD=new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                var abilities=type.getMethod("getAbilities",Game.class).getDeclaringClass();
                // The pinned multipart implementations only merge their engine
                // parts' ability lists. The subsequent zone scan still detects
                // a granted or printed hand mana ability on any of the parts.
                return (abilities==CardImpl.class || abilities==CardWithSpellOption.class || abilities==DoubleFacedCard.class)
                    && type.getMethod("getMainCard").getDeclaringClass()==CardImpl.class;
            }
            catch(ReflectiveOperationException ex) {return false;}
        }
    };
    private static Field field(Class<?> type,String name) {
        try {var f=type.getDeclaredField(name);return f.trySetAccessible()?f:null;}
        catch(ReflectiveOperationException | SecurityException ex) {return null;}
    }
    private FixedManaOptions() {}

    static ManaOptions calculate(Game game,Player player) {
        if(!(game instanceof SearchDuel) || !game.inCheckPlayableState() || CONDITION==null || AMOUNT==null
                || PREDICTABLE==null || WATCHERS==null || WATCHER_MAP==null) return null;
        try {return calculateFixed(game,player);}
        catch(IllegalAccessException ex) {return null;}
    }

    private static ManaOptions calculateFixed(Game game,Player player) throws IllegalAccessException {
        var state=game.getState();
        // The stock simulation fires tap-for-mana and mana-added events. Skip
        // those only when no observers can change their mana results. The three
        // engine-wide counter replacements don't handle any mana/activation event.
        for(var delayed:state.getDelayed()) if(!CastWorldSharing.ignoresProjectedMana(delayed))
            return fallback("fixedManaDelayedFallback",delayed);
        for(var trigger:state.getTriggers().values())
            if(!CastWorldSharing.ignoresProjectedMana(trigger))
                return fallback("fixedManaTriggerFallback",trigger);
        if(hasManaWatcher(state)) return fallback("fixedManaWatcherFallback");
        for(var effects:game.getContinuousEffects().allEffectsLists) for(var effect:effects) {
            switch(effect.getEffectType()) {
                // None of these dispatches during the projected mana events.
                case CONTINUOUS, COSTMODIFICATION, REQUIREMENT, SPLICE, RESTRICTION_UNTAP_NOT_MORE_THAN -> {}
                default -> {
                    // The stock canUseActivatedAbilities check below enforces this
                    // read-only restriction. Do not admit arbitrary restriction
                    // callbacks: their checks may change the legality snapshot.
                    var sources=effects.getAbility(effect.getId());
                    if(effect.getClass()==CantActivateAbilitiesOfPermanentTypesEffect.class && sources!=null
                            && sources.stream().allMatch(a -> a.getClass()==SimpleStaticAbility.class)) continue;
                    if(!CastWorldSharing.ignoresProjectedMana(game,effect,sources))
                        return fallback("fixedManaEffectFallback",effect);
                }
            }
        }
        for(var p:game.getPlayers().values()) if(!p.getAvailableTriggeredMana().isEmpty()) return null;
        if(!player.getManaPool().getConditionalMana().isEmpty()) return null;
        var playerId=player.getId();
        var total=player.getManaPool().getMana();
        ManaOptions available=null;
        boolean sawSource=false;
        var battlefield=game.getBattlefield();
        var permanents=game.getRangeOfInfluence()==RangeOfInfluence.ALL?battlefield.getAllPermanents()
            :battlefield.getActivePermanents(playerId,game);
        for(var permanent:permanents) {
            if(!permanent.isPhasedIn()) continue;
            if(permanent.getClass()!=PermanentCard.class && permanent.getClass()!=PermanentToken.class)
                return fallback("fixedManaSourceFallback");
            Mana first=null;
            Boolean usable=null;
            ArrayList<Mana> alternatives=null;
            for(var ability:permanent.getAbilities(game)) {
                if(!(ability instanceof ActivatedManaAbilityImpl mana) || !ability.getZone().match(Zone.BATTLEFIELD)) continue;
                var effect=tapEffect(mana,true);
                if(effect==null) return fallback("fixedManaSourceFallback",mana);
                sawSource=true;
                if(!mana.canActivate(playerId,game).canActivate()) continue;
                if(usable==null) usable=permanent.canUseActivatedAbilities(game);
                if(!usable) continue;
                var produced=effect.getManaTemplate();
                if(produced.getClass()!=Mana.class || produced.count()<=0) return null;
                if(first==null) first=produced;
                else {
                    if(alternatives==null) {alternatives=new ArrayList<>();alternatives.add(first);}
                    alternatives.add(produced);
                }
            }
            if(alternatives!=null) {
                if(available==null) {available=new ManaOptions();available.add(total);}
                addAlternatives(available,alternatives);
            } else if(first!=null) {
                if(available==null) total.add(first);else available.addMana(first);
            }
        }
        // Hand mana (e.g. Spirit Guides) is not a fixed tap source. Look at
        // actual zone abilities so granted or removed abilities are respected.
        for(var card:player.getHand().getCards(game)) {
            if(!STANDARD_HAND_CARD.get(card.getClass())) return fallback("fixedManaHandFallback",card);
            for(var ability:card.getAbilities(game))
                if(ability instanceof ActivatedManaAbilityImpl && ability.getZone().match(Zone.HAND))
                    return fallback("fixedManaHandFallback",ability);
        }
        ActionSearch.countPhase(sawSource?"fixedManaSimulationCopiesAvoided":"emptyManaSimulationCopiesAvoided");
        if(available==null) {
            // One ordinary total is already normalized; no variation set, copying, or hashing until now.
            var result=new ManaOptions();
            if(total.count()>0) result.add(total);
            return result;
        }
        // Normalization rehashes newly allocated entries after in-place addition.
        available.removeFullyIncludedVariations();
        available.remove(new Mana());
        return available;
    }

    static boolean fixedTap(ActivatedManaAbilityImpl mana) {
        if(CONDITION==null || PREDICTABLE==null || AMOUNT==null) return false;
        try {return tapEffect(mana,false)!=null;}
        catch(IllegalAccessException unavailable) {return false;}
    }
    // A type-changing layer can re-create a basic land's intrinsic mana
    // ability on every apply. Only the engine's exact, unconditional single
    // tap/one-mana primitives can ignore their regenerated original UUID.
    static String intrinsicLandMana(Ability ability) {
        if(!(ability instanceof BasicManaAbility mana) || CONDITION==null || AMOUNT==null
                || !mana.getSubAbilities().isEmpty() || !mana.getManaCostsToPay().isEmpty()) return null;
        try {
            var effect=tapEffect(mana,false);
            if(effect==null) return null;
            var template=effect.getManaTemplate();
            if(template.getClass()!=Mana.class || template.count()!=1 || template.countColored()+template.getColorless()!=1)
                return null;
            return template.toString();
        } catch(IllegalAccessException unavailable) {return null;}
    }
    private static BasicManaEffect tapEffect(ActivatedManaAbilityImpl mana,boolean projection) throws IllegalAccessException {
        boolean anyColor=projection && mana.getClass()==AnyColorManaAbility.class;
        if((!anyColor && !FIXED_ABILITIES.contains(mana.getClass())) || mana.getZone()!=Zone.BATTLEFIELD || CONDITION.get(mana)!=null
                || (mana.getClass()==SimpleManaAbility.class && !PREDICTABLE.getBoolean(mana))
                || mana.isPoolDependant() || !mana.getManaCosts().isEmpty() || mana.getTiming()!=TimingRule.INSTANT
                || mana.getModes().size()!=1 || mana.getCosts().size()!=1
                || mana.getCosts().get(0).getClass()!=TapSourceCost.class) return null;
        var mode=mana.getModes().getMode();
        if(mode==null || mode.getClass()!=Mode.class || !mode.getTargets().isEmpty() || mode.getEffects().size()!=1) return null;
        var effect=mode.getEffects().get(0);
        // Any-color output is deterministic only for the availability
        // check: an actual activation asks the player to name a color.
        if(anyColor) return effect.getClass()==AddManaOfAnyColorEffect.class && ANY_COLOR_AMOUNT!=null
            && ANY_COLOR_AMOUNT.get(effect)==null?(BasicManaEffect)effect:null;
        return effect.getClass()==BasicManaEffect.class && AMOUNT.get(effect)==null?(BasicManaEffect)effect:null;
    }
    private static ManaOptions fallback(String reason) {return fallback(reason,null);}
    private static ManaOptions fallback(String reason,Object callback) {
        ActionSearch.countPhase(reason);
        if(PROFILE_BLOCKERS && callback!=null) ActionSearch.countPhase(reason+":"+callback.getClass().getName());
        return null;
    }

    private static boolean hasManaWatcher(GameState state) throws IllegalAccessException {
        var map=WATCHER_MAP.get(WATCHERS.get(state));
        if(map instanceof CopyOnReadMap<?,?> deferred) {
            // Inspect class metadata without exposing or copying watcher values.
            boolean[] found={false};
            deferred.forEachMatchingClass(type -> {
                if((PROFILE_BLOCKERS || !found[0]) && WATCHES_MANA.get(type)) {watcherBlocker(type);found[0]=true;}
                return false;
            }, ignored -> {});
            return found[0];
        }
        if(map instanceof Map<?,?> watchers) {
            boolean found=false;
            for(var watcher:watchers.values()) if(WATCHES_MANA.get(watcher.getClass())) {
                watcherBlocker(watcher.getClass());
                if(!PROFILE_BLOCKERS) return true;
                found=true;
            }
            return found;
        }
        return true;
    }

    private static void watcherBlocker(Class<?> type) {
        if(PROFILE_BLOCKERS) ActionSearch.countPhase("fixedManaWatcherFallback:"+type.getName());
    }

    /** Same ordered union and dominance pruning as ManaOptions.addMana for multiple tap abilities. */
    private static void addAlternatives(ManaOptions available,List<Mana> alternatives) {
        var previous=new ArrayList<>(available);
        available.clear();
        for(var produced:alternatives) for(var current:previous) {
            var result=new Mana();
            result.add(current);result.add(produced);
            boolean dominated=false;
            for(var existing:available) {
                if(existing.equalManaValue(result)) {dominated=true;break;}
                var better=Mana.getMoreValuableMana(result,existing);
                if(better!=null) {existing.setToMana(better);dominated=true;break;}
            }
            if(!dominated) available.add(result);
        }
    }
}
