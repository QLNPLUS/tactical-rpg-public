package com.tactical.neoforge.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.tactical.neoforge.battle.EvokerFangsBridge;
import com.tactical.neoforge.battle.TacticalEvokerAccess;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.monster.Evoker;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The two facts an encounter needs about the vanilla spell goal it borrows: the object itself, and what its own
 * placement step really did.
 *
 * <p>The goal class is package-private, so it cannot be named from this mod. It is therefore reached exactly where
 * vanilla creates it - its own constructor - and the instance is stored on its evoker. That is the object the native
 * selector holds: no look-alike goal is created, no goal is removed from the selector, and the selector is never
 * ticked as a whole. An evoker whose goal was never constructed simply has none, and the encounter declines to cast
 * instead of inventing a spell.</p>
 *
 * <p>Both wrapped calls are the goal's <em>own</em> placement step, in vanilla's order: the real
 * {@code addFreshEntity} of the fang the ground scan produced, then the separate {@code ENTITY_PLACE} event for
 * that same point. Each report carries this very goal object, because two goals of one evoker - or two evokers -
 * may place entities in the same server tick and a nested callback must never fill this drive's receipt. Outside a
 * driven scope both calls run untouched, so a wild evoker's cast is exactly vanilla's.</p>
 */
@Mixin(targets = "net.minecraft.world.entity.monster.Evoker$EvokerAttackSpellGoal")
public abstract class EvokerAttackSpellGoalMixin {

    @Shadow @Final private Evoker this$0;

    /** Store the real goal on the body that created it, before anything can borrow it. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void tactical$captureFangGoal(CallbackInfo callback) {
        if (this$0 == null) return;
        ((TacticalEvokerAccess) this$0).tactical$setFangGoal((Goal) (Object) this);
    }

    /** The real placement of one candidate fang, with this goal object as the scope's identity. */
    @WrapOperation(method = "createSpellEntity",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;addFreshEntity(Lnet/minecraft/world/entity/Entity;)Z"))
    private boolean tactical$admitFang(Level level, Entity entity, Operation<Boolean> original) {
        return EvokerFangsBridge.admit((Goal) (Object) this, entity, () -> original.call(level, entity));
    }

    /**
     * The column gate, at the real candidate's own coordinates and before the native scan reads one block.
     *
     * <p>Vanilla's {@code createSpellEntity} starts by resolving the block at {@code (x, highest, z)} and walks down
     * to the lowest body's floor. An unloaded column there would make vanilla load or generate terrain far from the
     * battlefield, so the encounter refuses that exact column first - and a refusal leaves no block read, no
     * support decision and no placement behind. The same call is what proves the release really ran even when every
     * candidate of it is refused.</p>
     */
    @Inject(method = "createSpellEntity", at = @At("HEAD"), cancellable = true)
    private void tactical$gateCandidateColumn(double x, double z, double lowest, double highest, float rotation,
                                              int warmup, CallbackInfo callback) {
        if (!EvokerFangsBridge.candidateAllowed((Goal) (Object) this, x, z, lowest, highest)) callback.cancel();
    }

    /** Vanilla's own placement event for that same point: never announced for a candidate nobody placed. */
    @WrapOperation(method = "createSpellEntity",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;gameEvent(Lnet/minecraft/core/Holder;"
                            + "Lnet/minecraft/world/phys/Vec3;"
                            + "Lnet/minecraft/world/level/gameevent/GameEvent$Context;)V"))
    private void tactical$announcePlacement(Level level, Holder<GameEvent> event, Vec3 position,
                                            GameEvent.Context context, Operation<Void> original) {
        if (!EvokerFangsBridge.placementIsAnnounced((Goal) (Object) this)) return;
        original.call(level, event, position, context);
    }
}
