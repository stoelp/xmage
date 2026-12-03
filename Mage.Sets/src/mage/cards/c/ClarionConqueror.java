package mage.cards.c;

import mage.MageInt;
import mage.abilities.common.SimpleStaticAbility;
import mage.abilities.effects.common.CantActivateAbilitiesOfPermanentTypesEffect;
import mage.abilities.keyword.FlyingAbility;
import mage.cards.CardImpl;
import mage.cards.CardSetInfo;
import mage.constants.CardType;
import mage.constants.SubType;

import java.util.UUID;

/**
 * @author TheElk801
 */
public final class ClarionConqueror extends CardImpl {

    public ClarionConqueror(UUID ownerId, CardSetInfo setInfo) {
        super(ownerId, setInfo, new CardType[]{CardType.CREATURE}, "{2}{W}");

        this.subtype.add(SubType.DRAGON);
        this.power = new MageInt(3);
        this.toughness = new MageInt(3);

        // Flying
        this.addAbility(FlyingAbility.getInstance());

        // Activated abilities of artifacts, creatures, and planeswalkers can't be activated.
        this.addAbility(new SimpleStaticAbility(new CantActivateAbilitiesOfPermanentTypesEffect(
                "activated abilities of artifacts, creatures, and planeswalkers can't be activated",
                CardType.ARTIFACT, CardType.CREATURE, CardType.PLANESWALKER)));
    }

    private ClarionConqueror(final ClarionConqueror card) {
        super(card);
    }

    @Override
    public ClarionConqueror copy() {
        return new ClarionConqueror(this);
    }
}
