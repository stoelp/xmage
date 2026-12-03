package mage.abilities.effects.common;

import mage.abilities.Ability;
import mage.abilities.effects.RestrictionEffect;
import mage.constants.CardType;
import mage.constants.Duration;
import mage.game.Game;
import mage.game.permanent.Permanent;

import java.util.Arrays;
import java.util.EnumSet;

/** A read-only activation restriction based on the permanent's current card types. */
public final class CantActivateAbilitiesOfPermanentTypesEffect extends RestrictionEffect {
    private final EnumSet<CardType> types;

    public CantActivateAbilitiesOfPermanentTypesEffect(String rule, CardType first, CardType... otherTypes) {
        super(Duration.WhileOnBattlefield);
        this.types = EnumSet.of(first);
        this.types.addAll(Arrays.asList(otherTypes));
        this.staticText = rule;
    }

    private CantActivateAbilitiesOfPermanentTypesEffect(CantActivateAbilitiesOfPermanentTypesEffect effect) {
        super(effect);
        this.types = effect.types.clone();
    }

    @Override
    public boolean applies(Permanent permanent, Ability source, Game game) {
        for (CardType type : permanent.getCardType(game)) {
            if (types.contains(type)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean canUseActivatedAbilities(Permanent permanent, Ability source, Game game, boolean canUseChooseDialogs) {
        return false;
    }

    @Override
    public CantActivateAbilitiesOfPermanentTypesEffect copy() {
        return new CantActivateAbilitiesOfPermanentTypesEffect(this);
    }
}
