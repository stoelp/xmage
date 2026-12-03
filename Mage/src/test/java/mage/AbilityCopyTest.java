package mage;

import mage.abilities.Mode;
import mage.abilities.Modes;
import mage.abilities.mana.ManaOptions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AbilityCopyTest {

    @Test
    void manaOptionsCopyPreservesOrderAndDetachesMana() {
        ManaOptions options = new ManaOptions();
        assertTrue(options.copy().isEmpty());
        options.add(Mana.RedMana(1));
        assertNotSame(options.iterator().next(), options.copy().iterator().next());
        options.add(Mana.BlueMana(1));
        options.add(Mana.GenericMana(2));

        ManaOptions copy = options.copy();
        assertEquals(new ArrayList<>(options), new ArrayList<>(copy));
        copy.iterator().next().increaseBlue();
        assertEquals(0, options.iterator().next().getBlue());
    }

    @Test
    void modesCopyPreservesRulesOrderAndDuplicateSelections() {
        Modes modes = new Modes();
        Mode first = modes.getMode();
        Mode second = new Mode(null);
        modes.put(second.getId(), second);
        modes.clearSelectedModes();
        modes.setMayChooseSameModeMoreThanOnce(true);
        modes.addSelectedMode(second.getId());
        modes.addSelectedMode(first.getId());
        modes.addSelectedMode(second.getId());

        List<UUID> selected = modes.getSelectedModes();
        Modes copy = modes.copy();
        assertEquals(first.getId(), selected.get(0));
        assertEquals(selected, copy.getSelectedModes());
        for (UUID id : selected) {
            assertNotSame(modes.get(id), copy.get(id));
        }
        copy.removeSelectedMode(selected.get(2));
        assertEquals(selected, modes.getSelectedModes());
    }
}
