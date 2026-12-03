package mtg.ai;

import java.lang.reflect.Field;
import java.util.*;
import mage.abilities.*;
import mage.abilities.common.*;
import mage.abilities.common.delayed.*;
import mage.abilities.decorator.ConditionalContinuousEffect;
import mage.abilities.dynamicvalue.common.StaticValue;
import mage.abilities.effects.common.combat.CantBeBlockedByOneEffect;
import mage.abilities.effects.common.continuous.BecomesCreatureTypeTargetEffect;
import mage.abilities.effects.common.continuous.BoostSourceEffect;
import mage.abilities.effects.common.cost.SpellsCostReductionControllerEffect;
import mage.filter.FilterCard;
import mage.filter.predicate.mageobject.ColorlessPredicate;
import mage.abilities.effects.ContinuousEffect;
import mage.abilities.effects.ContinuousEffectImpl;
import mage.abilities.effects.EffectImpl;
import mage.abilities.effects.EntersBattlefieldEffect;
import mage.abilities.effects.common.CastSourceTriggeredAbility;
import mage.abilities.effects.common.CantBeCounteredControlledEffect;
import mage.abilities.effects.common.CantBeCounteredSourceEffect;
import mage.abilities.effects.common.DontUntapInControllersUntapStepAllEffect;
import mage.abilities.effects.common.DontUntapInControllersUntapStepSourceEffect;
import mage.abilities.effects.common.replacement.GraveyardFromAnywhereExileReplacementEffect;
import mage.abilities.effects.common.ruleModifying.CantCastDuringYourTurnEffect;
import mage.abilities.effects.common.ruleModifying.DontCauseTriggerEffect;
import mage.abilities.effects.common.combat.CanBlockOnlyFlyingEffect;
import mage.abilities.keyword.MobilizeAbility;
import mage.abilities.keyword.StormAbility;
import mage.abilities.keyword.WardAbility;
import mage.abilities.costs.*;
import mage.abilities.costs.common.SacrificeSourceCost;
import mage.abilities.costs.common.TapSourceCost;
import mage.abilities.costs.mana.*;
import mage.abilities.effects.keyword.*;
import mage.abilities.mana.ActivatedManaAbilityImpl;
import mage.abilities.meta.OrTriggeredAbility;
import mage.abilities.triggers.*;
import mage.cards.CardImpl;
import mage.constants.*;
import mage.game.*;
import mage.game.events.PlayerQueryEvent;
import mage.target.Target;
import mage.target.TargetPlayer;
import mage.target.common.TargetAnyTarget;
import mage.target.common.TargetCreaturePermanent;
import mage.target.targetpointer.FirstTargetPointer;
import mage.target.targetpointer.FixedTarget;
import mage.watchers.Watchers;
import mage.watchers.common.*;

/** Fail closed: only engine primitives audited to commute with hidden-world sampling. */
final class CastWorldSharing {
    private static final Field WATCHERS=field(GameState.class,"watchers"),
        CONDITION=field(ActivatedAbilityImpl.class,"condition"), MORE_MODES=field(Modes.class,"moreCondition"),
        RANDOM_MODE=field(Modes.class,"isRandom"), ALTERNATE_TRIGGERS=field(OrTriggeredAbility.class,"triggeredAbilities"),
        REDUCTION_AMOUNT=field(SpellsCostReductionControllerEffect.class,"amount"),
        REDUCTION_FILTER=field(SpellsCostReductionControllerEffect.class,"filter"),
        REDUCTION_MANA=field(SpellsCostReductionControllerEffect.class,"manaCostsToReduce"),
        REDUCTION_UP_TO=field(SpellsCostReductionControllerEffect.class,"upTo"),
        BOOST_POWER=field(BoostSourceEffect.class,"power"), BOOST_TOUGHNESS=field(BoostSourceEffect.class,"toughness");
    // These exact delayed selectors check only a step/phase event. Custom
    // expiry is a separate callback and is not covered by this audit.
    private static final Set<Class<?>> PHASE_DELAYED=Set.of(AtTheBeginOfCombatDelayedTriggeredAbility.class,
        AtTheEndOfCombatDelayedTriggeredAbility.class,AtTheBeginOfMainPhaseDelayedTriggeredAbility.class,
        AtTheBeginOfNextUpkeepDelayedTriggeredAbility.class,AtTheBeginOfYourNextUpkeepDelayedTriggeredAbility.class,
        AtTheBeginOfPlayersNextUpkeepDelayedTriggeredAbility.class,AtTheBeginOfYourNextDrawStepDelayedTriggeredAbility.class,
        AtTheBeginOfNextCleanupDelayedTriggeredAbility.class);
    private static final Set<Class<?>> WATCHER_TYPES=Set.of(BlockedAttackerWatcher.class,PlanarRollWatcher.class,
        AttackedThisTurnWatcher.class,CardsDrawnThisTurnWatcher.class,ManaSpentToCastWatcher.class,
        ManaPaidSourceWatcher.class,BlockingOrBlockedWatcher.class,EndStepCountWatcher.class,
        CommanderPlaysCountWatcher.class,CreaturesDiedWatcher.class,TemptedByTheRingWatcher.class,
        SpellsCastWatcher.class,AttackedOrBlockedThisCombatWatcher.class,PlayerDamagedBySourceWatcher.class,
        BloodthirstWatcher.class,CastSpellLastTurnWatcher.class,PlayerLostLifeWatcher.class,FirstStrikeWatcher.class,
        CardsDrawnDuringDrawStepWatcher.class,CastFromHandWatcher.class,PermanentWasCastWatcher.class,
        PlayerGainedLifeWatcher.class,RevoltWatcher.class,CompletedDungeonWatcher.class);
    // Pinned, package-private watchers of public payment or stack events.
    private static final Set<String> PUBLIC_WATCHERS=Set.of("mage.cards.c.CavernOfSoulsWatcher",
        "mage.cards.v.VeilOfSummerWatcher","mage.cards.d.DeafeningSilenceWatcher");
    // These exact event selectors cannot reach a trigger body during a cast
    // (no step changes, draws, attacks or battlefield entries).
    private static final Set<Class<?>> NON_CAST_TRIGGERS=Set.of(BeginningOfFirstMainTriggeredAbility.class,
        BeginningOfUpkeepTriggeredAbility.class,BeginningOfCombatTriggeredAbility.class,BeginningOfEndStepTriggeredAbility.class,
        EntersBattlefieldTriggeredAbility.class,EntersBattlefieldControlledTriggeredAbility.class,LandfallAbility.class,
        DealsDamageToACreatureTriggeredAbility.class,DealsDamageToAPlayerTriggeredAbility.class,
        DealsCombatDamageTriggeredAbility.class,DealsCombatDamageToAPlayerTriggeredAbility.class,
        AttacksWithCreaturesTriggeredAbility.class,AttacksTriggeredAbility.class,MobilizeAbility.class,
        OpponentDrawCardExceptFirstCardDrawStepTriggeredAbility.class);
    private static final Set<String> NON_CAST_TRIGGER_TYPES=Set.of("mage.cards.c.CityOfTraitorsTriggeredAbility",
        "mage.cards.c.CarpetOfFlowersTriggeredAbility","mage.game.command.RoomTriggeredAbility");
    // These can see sacrifice events from cast costs, but not projected mana.
    private static final Set<Class<?>> NON_MANA_ZONE_TRIGGERS=Set.of(DiesOneOrMoreTriggeredAbility.class,
        PutCardIntoGraveFromAnywhereAllTriggeredAbility.class);
    // These exact selectors require an entry or departure of their own
    // source. Off the battlefield they cannot match a supported package.
    private static final Set<Class<?>> BATTLEFIELD_TRANSITIONS=Set.of(LeavesBattlefieldTriggeredAbility.class,
        EntersBattlefieldOrDiesSourceTriggeredAbility.class);
    // These selectors may match package events but inspect only the event type.
    // Their trigger bodies are allowed only behind XMage's inactive-zone gate.
    private static final Set<Class<?>> ZONE_GATED_TRIGGERS=Set.of(DiesSourceTriggeredAbility.class,
        SpellCastControllerTriggeredAbility.class,SpellCastOpponentTriggeredAbility.class,CastSourceTriggeredAbility.class,
        BecomesTargetSourceTriggeredAbility.class,WardAbility.class,StormAbility.class);
    private static final Set<String> ZONE_GATED_TRIGGER_TYPES=Set.of("mage.abilities.keyword.ReplicateTriggeredAbility",
        "mage.cards.m.MurktideRegentTriggeredAbility","mage.cards.c.ChaliceOfTheVoidTriggeredAbility",
        "mage.cards.m.MoonshadowTriggeredAbility");
    // Rule/replacement dispatch can run a selector BEFORE checking its source
    // zone. Only names of pinned implementations with a pure selector go here.
    private static final Set<String> ZONE_GATED_RULE_TYPES=Set.of("mage.cards.g.GrafdiggersCageEffect",
        "mage.cards.g.GrafdiggersCageEffect2","mage.cards.d.DisruptorFluteCostEffect","mage.cards.p.PithingNeedleEffect");
    private static final Set<String> ZONE_GATED_REPLACEMENT_TYPES=Set.of("mage.cards.l.LeylineOfTheVoidEffect",
        "mage.cards.d.DampingSphereReplacementEffect","mage.cards.d.DauthiVoidwalkerReplacementEffect");
    // Exact pinned selectors which cannot reach their bodies during this operation.
    private static final Set<String> NON_CAST_EFFECT_TYPES=Set.of("mage.abilities.keyword.DredgeEffect",
        "mage.cards.j.JaceWielderOfMysteriesContinuousEffect","mage.cards.m.MoxDiamondReplacementEffect",
        "mage.cards.c.ContainmentPriestReplacementEffect","mage.cards.c.CavernOfSoulsCantCounterEffect");
    private static final boolean PROFILE_BLOCKERS="1".equals(System.getenv("MTG_AI_SEARCH_PROFILE_THREADS"));
    private static final ClassValue<Boolean> STANDARD_ZONE_GATE=new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                var gate=type.getMethod("isInUseableZone",Game.class,mage.MageObject.class,mage.game.events.GameEvent.class)
                    .getDeclaringClass();
                return (gate==AbilityImpl.class || gate==TriggeredAbilityImpl.class || type==DiesSourceTriggeredAbility.class)
                    && type.getMethod("getSourceId").getDeclaringClass()==AbilityImpl.class
                    && type.getMethod("getZone").getDeclaringClass()==AbilityImpl.class;
            } catch(ReflectiveOperationException unavailable) {return false;}
        }
    };
    private static final Set<Class<?>> MANA_COSTS=Set.of(ColoredManaCost.class,ColorlessManaCost.class,
        GenericManaCost.class,HybridManaCost.class,MonoHybridManaCost.class,ColorlessHybridManaCost.class);
    private static final TargetAnyTarget ANY=new TargetAnyTarget();
    private static final TargetCreaturePermanent CREATURE=new TargetCreaturePermanent();
    private static final ClassValue<Boolean> PLAIN_CARD=new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            // Card implementations normally configure abilities in their constructor.
            // A card overriding engine hooks (e.g. cast/zone movement) is not audited.
            for(var method:type.getMethods()) if(method.getDeclaringClass()!=CardImpl.class
                    && CardImpl.class.isAssignableFrom(method.getDeclaringClass())
                    && !method.getName().equals("copy")) return false;
            return CardImpl.class.isAssignableFrom(type);
        }
    };
    private static Field field(Class<?> owner,String name) {
        try {var field=owner.getDeclaredField(name);return field.trySetAccessible()?field:null;}
        catch(ReflectiveOperationException | RuntimeException unavailable) {return null;}
    }
    static boolean eligible(ActionSearch.Root root,UUID observer) {
        return root.snapshot instanceof SearchDuel && root.prefix.isEmpty()
            && root.driver instanceof ReplayFailureCapture.Operation op && op.kind().equals("priority")
            && observer.equals(op.actor()) && !ReplayFailureCapture.enabled() && !SearchModel.PROOF_ONLY.get();
    }
    record Audit(String blocker,String diagnostic,Set<UUID> stackSources) {
        boolean allows(ActionSearch.Answer selected) {
            return blocker==null && selected.action().equals("sendPlayerUUID")
                && !stackSources.contains(UUID.fromString(selected.value().toString()));
        }
    }
    static Audit audit(Game game,UUID actor) {
        var stackSources=new HashSet<UUID>();
        var blocker=quietBlocker(game,actor,stackSources);
        return blocker==null?new Audit(null,null,Set.copyOf(stackSources)):blocker;
    }
    private static Audit block(String kind,Object callback) {
        // Types can describe off-board registrations. Keep these out of
        // routine policy/recording diagnostics unless profiling is enabled.
        String detail=PROFILE_BLOCKERS && callback!=null?"castWorldBlocker:"+kind+":"+callback.getClass().getName():null;
        return new Audit(kind,detail,Set.of());
    }
    private static Audit quietBlocker(Game game,UUID actor,Set<UUID> stackSources) {
        if(WATCHERS==null || CONDITION==null || MORE_MODES==null || RANDOM_MODE==null) return block("engine",null);
        var state=game.getState();
        if(state.hasSimultaneousEvents()) return block("pending_events",null);
        for(var delayed:state.getDelayed()) if(!phaseDelayed(delayed)) return block("delayed",delayed);
        if(!game.getPlayer(actor).getAlternativeSourceCosts().isEmpty()
                || !game.getPlayer(actor).getManaPool().getConditionalMana().isEmpty()) return block("conditional_payment",null);
        for(var list:state.getContinuousEffects().allEffectsLists)
            for(var effect:list) if(!publicEffect(effect) && (!zoneGatedEffect(effect)
                    || !inactiveSources(game,list.getAbility(effect.getId()),stackSources))) return block("effect",effect);
        for(var trigger:state.getTriggers().values()) {
            var type=trigger.getClass();
            if(!ignoresCastEvents(trigger,0) && !(BATTLEFIELD_TRANSITIONS.contains(type)
                    && offBattlefield(game,trigger.getSourceId())) && (!(ZONE_GATED_TRIGGERS.contains(type)
                    || ZONE_GATED_TRIGGER_TYPES.contains(type.getName())) || !inactive(game,trigger,stackSources))) return block("trigger",trigger);
        }
        try {
            for(var watcher:((Watchers)WATCHERS.get(state)).values())
                if(!WATCHER_TYPES.contains(watcher.getClass()) && !PUBLIC_WATCHERS.contains(watcher.getClass().getName()))
                    return block("watcher",watcher);
        } catch(IllegalAccessException unavailable) {return block("engine",null);}
        // Playable/payment calculation can inspect a mana source even if the
        // saved route never taps it. Don't execute custom mana callbacks once
        // and assume their answer applies to the sibling worlds.
        for(var permanent:game.getBattlefield().getAllPermanents()) {
            var abilities=permanent.getAbilities(game);
            if(!abilities.getProtectionAbilities().isEmpty() || !plainMana(abilities,Zone.BATTLEFIELD))
                return block("permanent_legality",null);
        }
        for(var other:game.getPlayers().values()) if(!other.getAbilities().getProtectionAbilities().isEmpty()) return block("protection",null);
        var player=game.getPlayer(actor);
        for(var card:player.getHand().getCards(game))
            if(!plainMana(card.getAbilities(game),Zone.HAND)) return block("mana_source",null);
        for(var card:player.getGraveyard().getCards(game))
            if(!plainMana(card.getAbilities(game),Zone.GRAVEYARD)) return block("mana_source",null);
        return null;
    }
    private static boolean ignoresCastEvents(TriggeredAbility trigger,int nesting) {
        var type=trigger.getClass();
        return NON_CAST_TRIGGERS.contains(type) || NON_CAST_TRIGGER_TYPES.contains(type.getName())
            || ignoresAlternateEvents(trigger,false,nesting);
    }
    static boolean phaseDelayed(DelayedTriggeredAbility trigger) {
        var type=trigger.getClass();
        // These end-step implementations inherit the constant-false expiry
        // check even when configured with Duration.Custom.
        return type==AtTheBeginOfNextEndStepDelayedTriggeredAbility.class
            || type==AtTheBeginOfPlayersNextEndStepDelayedTriggeredAbility.class
            || PHASE_DELAYED.contains(type) && trigger.getDuration()!=Duration.Custom;
    }
    static boolean ignoresProjectedMana(DelayedTriggeredAbility trigger) {
        // Unlike a cast with a sacrifice cost, projecting mana cannot move a
        // permanent out of play. This exact delayed trigger has no custom expiry.
        return phaseDelayed(trigger) || trigger.getClass()==OnLeaveReturnExiledAbility.class;
    }
    // A fixed-source projection emits neither cast, target, phase nor zone changes.
    static boolean ignoresProjectedMana(TriggeredAbility trigger) {return ignoresProjectedMana(trigger,0);}
    private static boolean ignoresProjectedMana(TriggeredAbility trigger,int nesting) {
        var type=trigger.getClass();
        return NON_CAST_TRIGGERS.contains(type) || BATTLEFIELD_TRANSITIONS.contains(type) || NON_MANA_ZONE_TRIGGERS.contains(type)
            || ZONE_GATED_TRIGGERS.contains(type) || ZONE_GATED_TRIGGER_TYPES.contains(type.getName())
            || NON_CAST_TRIGGER_TYPES.contains(type.getName()) || ignoresAlternateEvents(trigger,true,nesting);
    }
    private static boolean ignoresAlternateEvents(TriggeredAbility trigger,boolean mana,int nesting) {
        // OrTriggeredAbility dispatches the selectors of its exact children;
        // knowing the wrapper type alone says nothing about those callbacks.
        if(trigger.getClass()!=OrTriggeredAbility.class || ALTERNATE_TRIGGERS==null || nesting>=4) return false;
        try {
            if(!(ALTERNATE_TRIGGERS.get(trigger) instanceof List<?> list)) return false;
            for(var child:list) if(!(child instanceof TriggeredAbility nested)
                    || !(mana?ignoresProjectedMana(nested,nesting+1):ignoresCastEvents(nested,nesting+1))) return false;
            return true;
        } catch(IllegalAccessException unavailable) {return false;}
    }
    static boolean ignoresProjectedMana(Game game,ContinuousEffect effect,Set<Ability> sources) {
        if(publicEffect(effect)) return true;
        var name=effect.getClass().getName();
        // Unlike the cast package, mana projection has no zone-change events.
        if(ZONE_GATED_RULE_TYPES.contains(name) || name.equals("mage.cards.d.DeafeningSilenceEffect")
                || effect.getClass()==CantCastDuringYourTurnEffect.class
                || effect.getClass()==GraveyardFromAnywhereExileReplacementEffect.class
                || name.equals("mage.abilities.effects.common.AdventureCastFromExileEffect")) return true;
        if(!ZONE_GATED_REPLACEMENT_TYPES.contains(name)) return false;
        // Damping Sphere can change TAPPED_FOR_MANA. Off-board, it cannot
        // participate; active Sphere must keep the original engine simulation.
        return !name.equals("mage.cards.d.DampingSphereReplacementEffect") || inactiveSources(game,sources,null);
    }
    private static boolean publicEffect(ContinuousEffect effect) {
        // These exact effects only use public state or handle events outside the package.
        var type=effect.getClass();
        return type==ShieldCounterEffect.class || type==StunCounterEffect.class || type==FinalityCounterEffect.class
            || type==EntersBattlefieldEffect.class || type==CanBlockOnlyFlyingEffect.class
            || type==CantBeCounteredControlledEffect.class || type==CantBeCounteredSourceEffect.class
            || type==CantCastDuringYourTurnEffect.class
            || type==DontUntapInControllersUntapStepAllEffect.class || type==DontUntapInControllersUntapStepSourceEffect.class
            || type==CantBeBlockedByOneEffect.class || auditedSpellReduction(effect) || fixedSourceBoost(effect)
            || type==BecomesCreatureTypeTargetEffect.class && (effect.getTargetPointer().getClass()==FirstTargetPointer.class
                || effect.getTargetPointer().getClass()==FixedTarget.class)
            || type.getName().equals("mage.abilities.keyword.AscendContinuousEffect")
            || NON_CAST_EFFECT_TYPES.contains(type.getName())
            || type.getName().equals("mage.abilities.common.MayCastFromGraveyardEffect")
            || type.getName().equals("mage.cards.n.NullRodCantActivateEffect")
            // Affinity counts controlled public permanents, not hidden cards.
            || type.getName().equals("mage.abilities.keyword.AffinityEffect")
            || type.getName().equals("mage.abilities.keyword.FlyingEffect")
            || type.getName().equals("mage.abilities.keyword.ShadowEffect");
    }
    private static boolean fixedSourceBoost(ContinuousEffect effect) {
        if(effect.getClass()!=BoostSourceEffect.class || BOOST_POWER==null || BOOST_TOUGHNESS==null) return false;
        try {
            var power=BOOST_POWER.get(effect);var toughness=BOOST_TOUGHNESS.get(effect);
            return power!=null && power.getClass()==StaticValue.class && toughness!=null && toughness.getClass()==StaticValue.class;
        } catch(IllegalAccessException unavailable) {return false;}
    }
    private static boolean auditedSpellReduction(ContinuousEffect effect) {
        // Spell-only, fixed generic reduction with predicates on public spell
        // characteristics. Do not admit dynamic values, callbacks or choices.
        if(effect.getClass()!=SpellsCostReductionControllerEffect.class || REDUCTION_AMOUNT==null
                || REDUCTION_FILTER==null || REDUCTION_MANA==null || REDUCTION_UP_TO==null) return false;
        try {
            var filter=REDUCTION_FILTER.get(effect);
            var amount=REDUCTION_AMOUNT.get(effect);
            return amount!=null && amount.getClass()==StaticValue.class && REDUCTION_MANA.get(effect)==null
                && !REDUCTION_UP_TO.getBoolean(effect) && filter!=null && filter.getClass()==FilterCard.class
                && ((FilterCard)filter).getExtraPredicates().isEmpty()
                && ((FilterCard)filter).getPredicates().stream()
                    .allMatch(p -> p==ColorlessPredicate.instance || p.getClass()==SubType.SubTypePredicate.class);
        } catch(IllegalAccessException unavailable) {return false;}
    }
    private static boolean zoneGatedEffect(ContinuousEffect effect) {
        // These durations don't invoke custom expiration during applyEffects.
        // The supported engine lists then gate their bodies on source zone.
        if(effect.getDuration()!=Duration.WhileOnBattlefield && effect.getDuration()!=Duration.WhileOnStack) return false;
        return switch(effect.getEffectType()) {
            case CONTINUOUS, ASTHOUGH, RESTRICTION, RESTRICTION_UNTAP_NOT_MORE_THAN, REQUIREMENT, COSTMODIFICATION -> true;
            case CONTINUOUS_RULE_MODIFICATION -> effect.getClass()==CantCastDuringYourTurnEffect.class
                || effect.getClass()==DontCauseTriggerEffect.class || ZONE_GATED_RULE_TYPES.contains(effect.getClass().getName())
                || effect.getClass().getName().equals("mage.cards.d.DeafeningSilenceEffect");
            case REPLACEMENT -> effect.getClass()==GraveyardFromAnywhereExileReplacementEffect.class
                || ZONE_GATED_REPLACEMENT_TYPES.contains(effect.getClass().getName());
            default -> false;
        };
    }
    private static boolean inactiveSources(Game game,Set<Ability> sources,Set<UUID> stackSources) {
        // Non-static effects (even those with a source) don't use this engine gate.
        if(sources==null || sources.isEmpty()) return false;
        for(var source:sources) if(!(source instanceof StaticAbility) || source.getAbilityType()!=AbilityType.STATIC
                || !inactive(game,source,stackSources)) return false;
        return true;
    }
    private static boolean inactive(Game game,Ability ability,Set<UUID> stackSources) {
        if(ability instanceof MageSingleton || !STANDARD_ZONE_GATE.get(ability.getClass())) return false;
        var id=ability.getSourceId();var zone=ability.getZone();
        if(id==null || zone!=Zone.BATTLEFIELD && zone!=Zone.STACK) return false;
        var object=game.getObject(id);
        if(!(object instanceof mage.cards.Card card)) return false;
        // These zones don't vary across sampled worlds. Neither an ordinary
        // cast nor its approved mana/cost primitives puts anything onto the
        // battlefield. A card can enter the stack; exclude that specific root
        // option rather than unrelated casts in the same decision.
        UUID main=card.getMainCard().getId();
        if(game.getState().getZone(id)==zone || game.getState().getZone(main)==zone || !offBattlefield(game,id)) return false;
        if(zone==Zone.STACK && stackSources!=null) {stackSources.add(main);stackSources.add(id);}
        return true;
    }
    private static boolean offBattlefield(Game game,UUID id) {
        return id!=null && game.getState().getZone(id)!=Zone.BATTLEFIELD
            && !game.checkShortLivingLKI(id,Zone.BATTLEFIELD) && !game.checkShortLivingLKI(id,Zone.GRAVEYARD)
            && game.getPermanentEntering(id)==null && game.getPermanent(id)==null;
    }
    private static boolean plainMana(Iterable<Ability> abilities,Zone zone) {
        for(var ability:abilities) if(ability instanceof ActivatedManaAbilityImpl mana && ability.getZone().match(zone)
                && !FixedManaOptions.fixedTap(mana)) return false;
        return true;
    }
    static boolean plainCard(mage.cards.Card card) {return PLAIN_CARD.get(card.getClass());}

    private static final ClassValue<Boolean> PLAIN_INACTIVE_EFFECT=new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            // Even off-board effects run these hooks during discard/expiry
            // checks. Do not equate an inactive source with a pure callback.
            try {
                return type.getMethod("isDiscarded").getDeclaringClass()==ContinuousEffectImpl.class
                    && type.getMethod("getDuration").getDeclaringClass()==ContinuousEffectImpl.class
                    && type.getMethod("getId").getDeclaringClass()==EffectImpl.class
                    && type.getMethod("getEffectType").getDeclaringClass()==EffectImpl.class;
            } catch(ReflectiveOperationException unavailable) {return false;}
        }
    };
    private static final Field CONDITIONAL_EFFECT=field(ConditionalContinuousEffect.class,"effect"),
        CONDITIONAL_OTHERWISE=field(ConditionalContinuousEffect.class,"otherwiseEffect");
    private static boolean quietInactiveMetadata(ContinuousEffect effect) {
        if(PLAIN_INACTIVE_EFFECT.get(effect.getClass())) return true;
        if(effect.getClass()!=ConditionalContinuousEffect.class || CONDITIONAL_EFFECT==null || CONDITIONAL_OTHERWISE==null)
            return false;
        // The exact decorator's discard hook checks its children's flags,
        // not its condition. Activation of the decorator is still blocked.
        try {
            var child=CONDITIONAL_EFFECT.get(effect);var otherwise=CONDITIONAL_OTHERWISE.get(effect);
            return child!=null && PLAIN_INACTIVE_EFFECT.get(child.getClass())
                && (otherwise==null || PLAIN_INACTIVE_EFFECT.get(otherwise.getClass()));
        } catch(IllegalAccessException unavailable) {return false;}
    }
    private static boolean normalizationBlocked(String kind,Object callback) {
        ActionSearch.countPhase("continuationPriorityBlocked:"+kind);
        if(PROFILE_BLOCKERS && callback!=null)
            ActionSearch.countPhase("continuationPriorityBlocker:"+kind+":"+callback.getClass().getName());
        return false;
    }
    /** Normalize only the first priority query of the same captured cast.
     * Unknown apply/expiry hooks, state triggers, and pending events stay uncached. */
    static boolean quietPriorityNormalization(Game game) {
        var state=game.getState();
        if(state.hasSimultaneousEvents()) return normalizationBlocked("pending_events",null);
        for(var delay:state.getDelayed()) if(!phaseDelayed(delay)) return normalizationBlocked("delayed",delay);
        for(var trigger:state.getTriggers().values()) if(trigger instanceof StateTriggeredAbility)
            return normalizationBlocked("state_trigger",trigger);
        for(var effects:state.getContinuousEffects().allEffectsLists)
            for(var effect:effects) if(!publicEffect(effect) && !(quietInactiveMetadata(effect)
                && zoneGatedEffect(effect) && inactiveSources(game,effects.getAbility(effect.getId()),null)))
                return normalizationBlocked("effect",effect);
        return true;
    }
    static boolean source(Game game,UUID actor,ActionSearch.Answer selected) {
        if(!selected.action().equals("sendPlayerUUID")) return false;
        UUID id=UUID.fromString(selected.value().toString());
        var object=game.getObject(id);
        if(object==null || game.getCard(id)==null || !PLAIN_CARD.get(game.getCard(id).getClass())) return false;
        boolean candidate=false;
        for(var ability:mage.util.CardUtil.getAbilities(object,game)) if(ability instanceof ActivatedAbility active) {
            if(active instanceof ActivatedManaAbilityImpl) {
                if(!activation(game,actor,active,true)) return false;
            } else {
                if(!activation(game,actor,active,false)) return false;
                candidate=true;
            }
        }
        return candidate;
    }
    static boolean activation(Game game,UUID actor,ActivatedAbility ability,boolean nested) {
        if(!(ability instanceof ActivatedAbilityImpl a) || a.getTargetAdjuster()!=null || a.getCostAdjuster()!=null
                || !a.getSubAbilities().isEmpty() || a.getModes().getClass()!=Modes.class
                || a.getModes().isMayChooseSameModeMoreThanOnce()) return false;
        try {
            if(CONDITION.get(a)!=null || MORE_MODES.get(a.getModes())!=null || RANDOM_MODE.getBoolean(a.getModes())) return false;
        } catch(IllegalAccessException unavailable) {return false;}
        if(nested) {
            if(!(a instanceof ActivatedManaAbilityImpl mana) || !FixedManaOptions.fixedTap(mana)) return false;
        } else if(a.getClass()==SpellAbility.class) {
            var spell=(SpellAbility)a;
            var card=game.getCard(a.getSourceId());
            var player=game.getPlayer(actor);
            if(card==null || !player.getHand().contains(card.getId()) || !PLAIN_CARD.get(card.getClass())
                    || spell.getSpellAbilityType()!=SpellAbilityType.BASE || spell.getSpellAbilityCastMode()!=SpellAbilityCastMode.NORMAL
                    || !player.getCastSourceIdWithAlternateMana().isEmpty()) return false;
            if(hasStackCallback(card.getInitAbilities())) return false;
            for(var other:card.getAbilities(game))
                if(other instanceof AlternativeSourceCosts || other instanceof OptionalAdditionalSourceCosts) return false;
        } else if((a.getClass()!=ActivatedAbilityImpl.class && a.getClass()!=SimpleActivatedAbility.class)
                || !a.isUsesStack() || game.getPermanent(a.getSourceId())==null) return false;
        for(var cost:a.getCosts()) if(cost.getClass()!=TapSourceCost.class
                && (nested || cost.getClass()!=SacrificeSourceCost.class)) return false;
        for(var cost:a.getManaCosts()) if(!mana(cost)) return false;
        for(var cost:a.getManaCostsToPay()) if(!mana(cost)) return false;
        for(var mode:a.getModes().values()) {
            if(mode.getClass()!=Mode.class || mode.getCost()!=null && !mana(mode.getCost())) return false;
            for(var target:mode.getTargets()) if(!target(target)) return false;
        }
        return true;
    }
    private static boolean hasStackCallback(Iterable<Ability> abilities) {
        for(var ability:abilities) if(((ability instanceof StaticAbility || ability instanceof TriggeredAbility)
                && ability.getZone().match(Zone.STACK)) || hasStackCallback(ability.getSubAbilities())) return true;
        return false;
    }
    static boolean packageQuery(PlayerQueryEvent event) {
        return switch(event.getQueryType()) {
            case PLAY_MANA, PICK_TARGET, CHOOSE_MODE -> true;
            case SELECT -> event.getAbilities()!=null;
            default -> false;
        };
    }
    // A second line of defense against hidden operations missed by the
    // primitive checks. Compare only within the leader, never across worlds.
    record HiddenLayout(List<List<UUID>> libraries,List<Set<UUID>> otherHands) {
        static HiddenLayout capture(Game game,UUID observer) {
            var libraries=new ArrayList<List<UUID>>(2);var otherHands=new ArrayList<Set<UUID>>(1);
            for(var player:game.getPlayers().values()) {
                libraries.add(player.getLibrary().getCardList());
                if(!player.getId().equals(observer)) otherHands.add(Set.copyOf(player.getHand()));
            }
            return new HiddenLayout(libraries,otherHands);
        }
        boolean unchanged(Game game,UUID observer) {return equals(capture(game,observer));}
    }
    static SearchKnowledge.Constraints afterCast(Game game,ActionSearch.Run run) {
        // XMage copies pending simultaneous-event references, not the events.
        if(game.getState().hasSimultaneousEvents() || !run.packageLayout.unchanged(game,run.observer)) return null;
        SearchKnowledge.Constraints post;
        try {post=SearchKnowledge.capture(game,run.observer,null);}
        catch(ActionSearch.Cut unavailable) {return null;}
        var expected=new HashSet<>(run.knowledge.hands.getOrDefault(run.observer,Set.of()));
        if(run.packageSpell && !expected.remove(run.initialSource)) return null;
        if(!expected.equals(post.hands.get(run.observer)) || !post.libraries.equals(run.knowledge.libraries)
                || !post.top.equals(run.knowledge.top)) return null;
        for(var hand:post.hands.entrySet()) if(!hand.getKey().equals(run.observer)
                && !hand.getValue().equals(run.knowledge.hands.get(hand.getKey()))) return null;
        // Keep the original iteration order: the sampler's shuffle must have
        // exactly the same inputs as it would have at the root of this world.
        post.libraries.putAll(run.knowledge.libraries);post.top.putAll(run.knowledge.top);
        post.hands.putAll(run.knowledge.hands);post.hands.put(run.observer,expected);
        return post;
    }
    private static boolean mana(Cost cost) {return MANA_COSTS.contains(cost.getClass());}
    private static boolean target(Target target) {
        if(target.getClass()==TargetAnyTarget.class) {
            var any=(TargetAnyTarget)target;
            var filter=(mage.filter.common.FilterPermanentOrPlayer)any.getFilter();
            return filter.getClass()==mage.filter.common.FilterAnyTarget.class
                && filter.getPlayerFilter().getClass()==mage.filter.FilterPlayer.class
                && filter.getPlayerFilter().getPredicates().isEmpty()
                && any.getFilterPermanent().getClass()==ANY.getFilterPermanent().getClass()
                && any.getFilterPermanent().getPredicates().equals(ANY.getFilterPermanent().getPredicates());
        }
        if(target.getClass()==TargetPlayer.class) return target.getFilter().getClass()==mage.filter.FilterPlayer.class
            && target.getFilter().getPredicates().isEmpty();
        return target.getClass()==TargetCreaturePermanent.class && target.getFilter().getClass()==CREATURE.getFilter().getClass()
            && target.getFilter().getPredicates().equals(CREATURE.getFilter().getPredicates());
    }
}
