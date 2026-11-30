package com.tactical.neoforge.mixin;

import com.tactical.neoforge.battle.TacticalEvokerFangsAccess;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.EvokerFangs;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Objects;
import java.util.function.Predicate;

/**
 * The encounter's authority over the one fang it really placed, plus the saving rule that keeps that authority
 * honest.
 *
 * <p>Vanilla's fang keeps its {@code Warmup} and its {@code Owner} in NBT, but there is no NBT for a battle's
 * authority: a fang restored from a save would be a fang nobody can refuse, aimed at whatever its old owner
 * happened to lock before the world was written. A fang this encounter marked is therefore battle-transient and
 * never saved, while a wild fang keeps vanilla's own {@link Entity#shouldBeSaved()} answer untouched.</p>
 *
 * <p>Damage is refused, never rewritten: the native {@code dealDamageTo} runs exactly as vanilla wrote it, after
 * the encounter's own predicate has had the only word this mod needs - whether this fang may hurt that body at all
 * right now.</p>
 */
@Mixin(EvokerFangs.class)
public abstract class TacticalEvokerFangsMixin extends Entity implements TacticalEvokerFangsAccess {

    @Unique private Predicate<LivingEntity> tactical$hitGuard;

    @Unique private boolean tactical$released;

    /**
     * Never invoked: the mixin class only borrows the target's parent type so the inherited saving answer stays
     * reachable, and mixin merges this body into the real entity instead of constructing it.
     */
    private TacticalEvokerFangsMixin(EntityType<?> type, Level level) {
        super(type, level);
    }

    @Override
    public void tactical$bindFangHitGuard(Predicate<LivingEntity> hitGuard) {
        if (tactical$hitGuard != null) {
            throw new IllegalStateException("Fang already belongs to an encounter cast");
        }
        tactical$hitGuard = Objects.requireNonNull(hitGuard, "hitGuard");
        tactical$released = false;
    }

    @Override
    public void tactical$releaseFangHitGuard() {
        tactical$released = true;
    }

    @Override
    public boolean tactical$isEncounterFang() {
        return tactical$hitGuard != null;
    }

    /**
     * A battle fang is never saved; a wild fang answers exactly as vanilla does.
     *
     * <p>This is the one place the mark changes vanilla behaviour, and it is deliberate: the encounter's own
     * authority cannot survive a save, so keeping the entity would restore a fang that could hurt anybody.</p>
     */
    @Override
    public boolean shouldBeSaved() {
        if (tactical$isEncounterFang()) return false;
        return super.shouldBeSaved();
    }

    @Inject(method = "dealDamageTo", at = @At("HEAD"), cancellable = true)
    private void tactical$guardFangDamage(LivingEntity target, CallbackInfo callback) {
        if (tactical$hitGuard == null) return;
        if (tactical$released || !tactical$hitGuard.test(target)) callback.cancel();
    }
}
