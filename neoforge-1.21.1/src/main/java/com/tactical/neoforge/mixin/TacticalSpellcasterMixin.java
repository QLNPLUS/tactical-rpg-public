package com.tactical.neoforge.mixin;

import com.tactical.neoforge.battle.TacticalSpellcasterAccess;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.entity.monster.SpellcasterIllager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * The spell-casting pose one controlled illager borrows, reached without naming vanilla's inner spell enum.
 *
 * <p>Vanilla keeps the pose in a protected counter and in a synched byte. A battle holds its units under
 * {@code NoAI}, which is exactly the state in which {@code SpellcasterIllager.customServerAiStep} never runs - so
 * the encounter owns the countdown and, at its end, writes the same "none" value vanilla's own casting goal stop
 * writes. No other vanilla field is read or written, and a body this encounter does not hold never sees this seam
 * called.</p>
 */
@Mixin(SpellcasterIllager.class)
public abstract class TacticalSpellcasterMixin implements TacticalSpellcasterAccess {

    @Shadow protected int spellCastingTickCount;

    @Shadow private static EntityDataAccessor<Byte> DATA_SPELL_CASTING_ID;

    @Override
    public int tactical$spellCastingTicks() {
        return spellCastingTickCount;
    }

    @Override
    public void tactical$spellCastingTicks(int ticks) {
        spellCastingTickCount = ticks;
    }

    @Override
    public boolean tactical$castingSpell() {
        return spellCastingTickCount > 0;
    }

    @Override
    public void tactical$clearSpellPose() {
        spellCastingTickCount = 0;
        // The same value vanilla's own SpellcasterCastingSpellGoal.stop writes: spell id zero is "none".
        ((SpellcasterIllager) (Object) this).getEntityData().set(DATA_SPELL_CASTING_ID, (byte) 0);
    }
}
