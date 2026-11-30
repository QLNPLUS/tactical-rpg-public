package com.tactical.neoforge.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.tactical.neoforge.battle.EvokerSummonBridge;
import com.tactical.neoforge.battle.TacticalEvokerAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.monster.Evoker;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.scores.PlayerTeam;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The facts an encounter needs about the vanilla vex summon it borrows: the object itself, the exact birth point
 * each iteration computes, and what its own placement step really did.
 *
 * <p>The goal class is package-private, so it cannot be named from this mod. It is therefore reached exactly where
 * vanilla creates it - its own constructor - and the instance is stored on its evoker. That is the object the native
 * selector holds: no look-alike goal is created, no goal is removed from the selector, and the selector is never
 * ticked as a whole. An evoker whose goal was never constructed simply has none, and the encounter declines to
 * summon instead of inventing a child.</p>
 *
 * <p>Everything wrapped here is that goal's <em>own</em> {@code performSpellCasting}, in vanilla's order: the birth
 * point computed from the caster's block position, the entity created from {@code EntityType.VEX}, the native team
 * entry, the real {@code addFreshEntityWithPassengers}, and the separate {@code ENTITY_PLACE} event for that same
 * point. Each report carries this very goal object, because two goals of one evoker - or two evokers - may summon in
 * the same server tick and a nested callback must never fill this drive's receipt. Outside a driven scope every call
 * runs untouched, so a wild evoker's summon is exactly vanilla's.</p>
 *
 * <p>The candidate is read where vanilla computes it, so an unloaded column or a point outside this battlefield
 * refuses the iteration <em>before</em> an entity exists - vanilla's own null-candidate branch is what the native
 * code then takes, with no difficulty roll, no owner, no lifetime, no team entry and no placement event.</p>
 */
@Mixin(targets = "net.minecraft.world.entity.monster.Evoker$EvokerSummonSpellGoal")
public abstract class EvokerSummonSpellGoalMixin {

    @Shadow @Final private Evoker this$0;

    /** Store the real goal on the body that created it, before anything can borrow it. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void tactical$captureSummonGoal(CallbackInfo callback) {
        if (this$0 == null) return;
        ((TacticalEvokerAccess) this$0).tactical$setSummonGoal((Goal) (Object) this);
    }

    /** This iteration's real birth point: the caster's block position plus vanilla's own random offsets. */
    @WrapOperation(method = "performSpellCasting",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/core/BlockPos;offset(III)Lnet/minecraft/core/BlockPos;"))
    private BlockPos tactical$captureCandidate(BlockPos base, int dx, int dy, int dz, Operation<BlockPos> original) {
        BlockPos candidate = original.call(base, dx, dy, dz);
        EvokerSummonBridge.candidateAt((Goal) (Object) this, candidate);
        return candidate;
    }

    /** The column/zone gate, at the real candidate and before a single block of it is read or a child exists. */
    @WrapOperation(method = "performSpellCasting",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/EntityType;"
                            + "create(Lnet/minecraft/world/level/Level;)Lnet/minecraft/world/entity/Entity;"))
    private Entity tactical$gateCandidate(EntityType<Entity> type, Level level, Operation<Entity> original) {
        if (!EvokerSummonBridge.mayCreate((Goal) (Object) this)) return null;
        Entity created = original.call(type, level);
        if (created instanceof Vex vex) EvokerSummonBridge.created((Goal) (Object) this, vex);
        return created;
    }

    /**
     * Vanilla's own team entry for that child: reported so an abandoned batch can give it back.
     *
     * <p>The membership is read before and after the native call and compared, because the native write can change
     * that roster and then throw: a boolean that never returned would otherwise hide the one entry an abandoned
     * batch has to give back. The report itself runs in a {@code finally}, so it happens on both paths.</p>
     */
    @WrapOperation(method = "performSpellCasting",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/ServerScoreboard;"
                            + "addPlayerToTeam(Ljava/lang/String;Lnet/minecraft/world/scores/PlayerTeam;)Z"))
    private boolean tactical$reportTeamEntry(ServerScoreboard scoreboard, String name, PlayerTeam team,
                                             Operation<Boolean> original) {
        PlayerTeam before = scoreboard == null || name == null ? null : scoreboard.getPlayersTeam(name);
        boolean added = false;
        try {
            added = original.call(scoreboard, name, team);
            return added;
        } finally {
            PlayerTeam after = scoreboard == null || name == null ? null : scoreboard.getPlayersTeam(name);
            EvokerSummonBridge.teamEntry((Goal) (Object) this, scoreboard, name, before, after, added);
        }
    }

    /** The real placement of one candidate child, owned and proved by this encounter inside the driven scope. */
    @WrapOperation(method = "performSpellCasting",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;"
                            + "addFreshEntityWithPassengers(Lnet/minecraft/world/entity/Entity;)V"))
    private void tactical$placeCandidate(ServerLevel level, Entity entity, Operation<Void> original) {
        EvokerSummonBridge.place((Goal) (Object) this, level, entity, () -> original.call(level, entity));
    }

    /**
     * Vanilla's own placement event for that same point, captured instead of emitted.
     *
     * <p>It is replayed by the settlement of the batch it belongs to, so a refused candidate or an abandoned batch
     * never announces a birth the encounter does not own.</p>
     */
    @WrapOperation(method = "performSpellCasting",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;gameEvent("
                            + "Lnet/minecraft/core/Holder;"
                            + "Lnet/minecraft/core/BlockPos;"
                            + "Lnet/minecraft/world/level/gameevent/GameEvent$Context;)V"))
    private void tactical$capturePlacement(ServerLevel level, Holder<GameEvent> event, BlockPos position,
                                           GameEvent.Context context, Operation<Void> original) {
        EvokerSummonBridge.recordPlacement((Goal) (Object) this, event, position, context,
                () -> original.call(level, event, position, context));
    }
}
