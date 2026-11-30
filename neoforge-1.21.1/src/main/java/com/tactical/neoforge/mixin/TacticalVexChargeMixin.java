package com.tactical.neoforge.mixin;

import com.tactical.neoforge.battle.TacticalVexAccess;
import com.tactical.neoforge.battle.VexChargeBridge;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * The native charge goal one controlled vex really owns, plus the one frame door its own movement needs.
 *
 * <p>The goal is captured in its own constructor, exactly where vanilla creates it while the entity is still being
 * constructed, and is only ever read back through this seam - no goal is created, added, removed or ticked by the
 * selector here. The field carries no initializer on purpose: a field initializer would run <em>after</em>
 * {@code registerGoals} and would erase the capture.</p>
 *
 * <p>The two overrides are the whole of this mod's involvement in that body's own movement: vanilla's {@code travel}
 * refuses to move a body that is not locally controlled (and a battle holds every unit under {@code NoAI}), so that
 * answer is opened for this exact body inside this exact driven frame and nowhere else; and vanilla's own
 * {@code move} is offered to the encounter's sweep proof before it may happen. A vex nobody drives answers both
 * questions exactly as vanilla does, and no selector, AI flag or collision flag is changed by either.</p>
 */
@Mixin(Vex.class)
public abstract class TacticalVexChargeMixin extends Monster implements TacticalVexAccess {

    @Unique private Goal tactical$chargeGoal;

    /**
     * Never invoked: the mixin class only borrows the target's parent type so the inherited movement and control
     * answers stay reachable, and mixin merges this body into the real entity instead of constructing it.
     */
    private TacticalVexChargeMixin(EntityType<? extends Monster> type, Level level) {
        super(type, level);
    }

    @Override
    public void tactical$setChargeGoal(Goal goal) {
        tactical$chargeGoal = goal;
    }

    @Override
    public Goal tactical$chargeGoal() {
        return tactical$chargeGoal;
    }

    @Override
    public boolean tactical$chargeGoalInstalled() {
        if (tactical$chargeGoal == null) return false;
        for (WrappedGoal wrapped : ((MobGoalSelectorAccess) this).tactical$goalSelector().getAvailableGoals()) {
            if (wrapped.getGoal() == tactical$chargeGoal) return true;
        }
        return false;
    }

    /**
     * Whether this body's own server frame is being driven right now.
     *
     * <p>Vanilla's answer is kept for every other moment, so a released or wild vex is exactly as controlled as it
     * always was - the whole point is that only one exact frame of one exact body ever changes it.</p>
     */
    @Override
    public boolean isControlledByLocalInstance() {
        if (VexChargeBridge.controlsFrame((Vex) (Object) this)) return true;
        return super.isControlledByLocalInstance();
    }

    /** That exact body's own native move, offered to the charge's own sweep proof before it may happen. */
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = "move",
            at = @org.spongepowered.asm.mixin.injection.At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/monster/Monster;"
                            + "move(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V"))
    private void tactical$guardChargeMove(Vex receiver, MoverType type, Vec3 delta,
                                          com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> original) {
        Vex body = (Vex) (Object) this;
        VexChargeBridge.move((Goal) tactical$chargeGoal, body, type, delta,
                () -> original.call(receiver, type, delta));
    }
}
