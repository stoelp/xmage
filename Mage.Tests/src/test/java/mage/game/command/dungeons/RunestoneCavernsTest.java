package mage.game.command.dungeons;

import mage.abilities.common.SimpleActivatedAbility;
import mage.abilities.costs.mana.GenericManaCost;
import mage.constants.PhaseStep;
import mage.constants.Zone;
import org.junit.Test;
import org.mage.test.serverside.base.CardTestPlayerBase;

public class RunestoneCavernsTest extends CardTestPlayerBase {
    private void activateCaverns(String exiledCard) {
        removeAllCardsFromLibrary(playerA);
        addCard(Zone.LIBRARY, playerA, exiledCard, 2);
        addCustomCardWithAbility("tester", playerA,
                new SimpleActivatedAbility(new RunestoneCavernsEffect(), new GenericManaCost(0)));
        activateAbility(1, PhaseStep.PRECOMBAT_MAIN, playerA, "{0}:");
        setStopAt(1, PhaseStep.POSTCOMBAT_MAIN);
        setStrictChooseMode(true);
    }

    @Test
    public void failedCastsDoNotPromptToRetry() {
        addCard(Zone.BATTLEFIELD, playerB, "Drannith Magistrate");
        activateCaverns("Lotus Petal");
        setChoice(playerA, true);
        setChoice(playerA, true);

        execute();

        assertExileCount(playerA, "Lotus Petal", 2);
    }

    @Test
    public void canPlayAnExiledLand() {
        activateCaverns("Mountain");
        setChoice(playerA, true);
        setChoice(playerA, false);
        setChoice(playerA, false); // Decline to reconsider the remaining card.

        execute();

        assertPermanentCount(playerA, "Mountain", 1);
        assertExileCount(playerA, "Mountain", 1);
    }
}
