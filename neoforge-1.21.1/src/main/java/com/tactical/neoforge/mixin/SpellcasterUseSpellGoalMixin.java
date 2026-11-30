package com.tactical.neoforge.mixin;

import com.tactical.neoforge.battle.SpellUseGoalAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * The two counters every {@code SpellcasterUseSpellGoal} owns, exposed read/write for one purpose: an admission
 * that borrows a wild caster has to be able to take it out of its old spell exactly, and a released caster has to be
 * left as a plain vanilla caster again.
 *
 * <p>{@code attackWarmupDelay} is the whole native charge arithmetic and {@code nextAttackTickCount} is vanilla's own
 * "do not cast again before" stamp. Nothing else of the goal is touched, and no behaviour is changed by this
 * mixin.</p>
 */
@Mixin(targets = "net.minecraft.world.entity.monster.SpellcasterIllager$SpellcasterUseSpellGoal")
public abstract class SpellcasterUseSpellGoalMixin implements SpellUseGoalAccess {

    @Shadow protected int attackWarmupDelay;

    @Shadow protected int nextAttackTickCount;

    @Override
    public int tactical$warmupDelay() {
        return attackWarmupDelay;
    }

    @Override
    public int tactical$nextAttackTick() {
        return nextAttackTickCount;
    }

    @Override
    public void tactical$resetCounters(int warmupDelay, int nextAttackTick) {
        attackWarmupDelay = warmupDelay;
        nextAttackTickCount = nextAttackTick;
    }
}
