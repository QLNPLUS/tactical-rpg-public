package com.tactical.neoforge.mixin;

import com.tactical.neoforge.battle.TacticalSummonedVexAccess;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.Objects;
import java.util.UUID;

/**
 * The mark one encounter puts on the exact vexes it really summoned, plus the saving rule that keeps that mark
 * honest.
 *
 * <p>Vanilla's vex writes {@code BoundX}/{@code BoundY}/{@code BoundZ} and {@code LifeTicks} into its own NBT and
 * keeps its owner only in a field nothing persists, so a vex restored from a save is a body whose limited life kept
 * counting while the world was closed and whose owner is simply gone. There is therefore no NBT this encounter could
 * write to keep its authority over a summoned child: the mark is held on the instance and a marked child is
 * battle-transient, so it is never saved at all. A wild vex nobody marked keeps vanilla's own
 * {@link net.minecraft.world.entity.Entity#shouldBeSaved()} answer untouched.</p>
 *
 * <p>Exactly two things change on a marked body, and both are deliberate: the saving answer, and the fact that this
 * encounter can recognise it again by the mark. Its {@code tick}, its native limited life, its starvation damage, its
 * owner alliance and its own goals are all untouched - the encounter only decides when it may act.</p>
 */
@Mixin(Vex.class)
public abstract class TacticalSummonedVexMixin extends Monster implements TacticalSummonedVexAccess {

    @Unique private UUID tactical$summonEncounterId;

    /**
     * Never invoked: the mixin class only borrows the target's parent type so the inherited saving answer stays
     * reachable, and mixin merges this body into the real entity instead of constructing it.
     */
    private TacticalSummonedVexMixin(EntityType<? extends Monster> type, Level level) {
        super(type, level);
    }

    @Override
    public void tactical$bindSummonMark(UUID encounterId) {
        if (tactical$summonEncounterId != null) {
            throw new IllegalStateException("Vex already belongs to an encounter summon");
        }
        tactical$summonEncounterId = Objects.requireNonNull(encounterId, "encounterId");
    }

    @Override
    public boolean tactical$isEncounterSummon() {
        return tactical$summonEncounterId != null;
    }

    @Override
    public UUID tactical$summonEncounterId() {
        return tactical$summonEncounterId;
    }

    /**
     * A summoned child is never saved - including one that is dying, one whose removal already failed and one that is
     * still waiting for a settlement that may never come. A wild vex answers exactly as vanilla does.
     *
     * <p>This is the one place the mark changes vanilla behaviour: a saved child would be a body no turn of this
     * encounter can ever end, holding a lifetime that expired while the world was closed.</p>
     */
    @Override
    public boolean shouldBeSaved() {
        if (tactical$isSummonMarked()) return false;
        return super.shouldBeSaved();
    }

    @Unique
    private boolean tactical$isSummonMarked() {
        return tactical$summonEncounterId != null;
    }
}
