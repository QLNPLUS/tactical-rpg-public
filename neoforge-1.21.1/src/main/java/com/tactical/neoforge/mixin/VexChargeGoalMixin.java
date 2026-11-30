package com.tactical.neoforge.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.tactical.neoforge.battle.TacticalVexAccess;
import com.tactical.neoforge.battle.VexChargeBridge;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.monster.Vex;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The two facts an encounter needs about the vanilla charge it borrows: the goal object itself, and what its own
 * contact branch really did.
 *
 * <p>The goal class is package-private, so it cannot be named from this mod. It is therefore reached exactly where
 * vanilla creates it - its own constructor - and the instance is stored on its vex. That is the object the native
 * selector holds: no look-alike goal is created, no goal is removed from the selector, and the selector is never
 * ticked as a whole. A vex whose goal was never constructed simply has none, and the encounter declines to charge
 * instead of inventing a flight.</p>
 *
 * <p>The wrapped call is that goal's own contact step: vanilla tests the real body-box intersection itself and then
 * calls {@code doHurtTarget}. The encounter answers one question before that native call - whether this exact body
 * may hurt that exact body right now - and records the very boolean the native call returned. Outside a driven frame
 * the call runs untouched, so a wild vex's charge is exactly vanilla's.</p>
 */
@Mixin(targets = "net.minecraft.world.entity.monster.Vex$VexChargeAttackGoal")
public abstract class VexChargeGoalMixin {

    /** Store the real goal on the body that created it, taken from its own constructor argument. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void tactical$captureChargeGoal(Vex owner, CallbackInfo callback) {
        if (owner == null) return;
        ((TacticalVexAccess) owner).tactical$setChargeGoal((Goal) (Object) this);
    }

    /** The one contact branch of that goal, asked before vanilla may hurt that body. */
    @WrapOperation(method = "tick",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/monster/Vex;"
                            + "doHurtTarget(Lnet/minecraft/world/entity/Entity;)Z"))
    private boolean tactical$guardChargeHurt(Vex body, Entity victim, Operation<Boolean> original) {
        if (victim == null) return false;
        if (!(victim instanceof LivingEntity living)) return original.call(body, victim);
        return VexChargeBridge.hurt((Goal) (Object) this, body, living, () -> original.call(body, victim));
    }
}
