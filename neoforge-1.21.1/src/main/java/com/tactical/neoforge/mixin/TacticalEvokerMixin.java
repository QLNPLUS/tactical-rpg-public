package com.tactical.neoforge.mixin;

import com.tactical.neoforge.battle.TacticalEvokerAccess;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.monster.Evoker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * The native fang and summon goals one controlled evoker really owns.
 *
 * <p>Both goals are captured in their own constructors, exactly where vanilla creates them while the entity is still
 * being constructed, and are only ever read back through this seam - no goal is created, added, removed or ticked
 * here. The fields carry no initializer on purpose: a field initializer would run <em>after</em> {@code registerGoals}
 * and would erase the capture.</p>
 */
@Mixin(Evoker.class)
public abstract class TacticalEvokerMixin implements TacticalEvokerAccess {

    @Unique private Goal tactical$fangGoal;

    @Unique private Goal tactical$summonGoal;

    @Override
    public void tactical$setFangGoal(Goal goal) {
        tactical$fangGoal = goal;
    }

    @Override
    public Goal tactical$fangGoal() {
        return tactical$fangGoal;
    }

    @Override
    public boolean tactical$fangGoalInstalled() {
        return tactical$goalInstalled(tactical$fangGoal);
    }

    @Override
    public void tactical$setSummonGoal(Goal goal) {
        tactical$summonGoal = goal;
    }

    @Override
    public Goal tactical$summonGoal() {
        return tactical$summonGoal;
    }

    @Override
    public boolean tactical$summonGoalInstalled() {
        return tactical$goalInstalled(tactical$summonGoal);
    }

    @Unique
    private boolean tactical$goalInstalled(Goal goal) {
        if (goal == null) return false;
        for (WrappedGoal wrapped : ((MobGoalSelectorAccess) this).tactical$goalSelector().getAvailableGoals()) {
            if (wrapped.getGoal() == goal) return true;
        }
        return false;
    }
}
