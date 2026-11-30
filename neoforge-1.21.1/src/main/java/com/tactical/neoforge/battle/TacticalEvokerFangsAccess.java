package com.tactical.neoforge.battle;

import net.minecraft.world.entity.LivingEntity;

import java.util.function.Predicate;

/**
 * Binds the authority of an encounter cast to the exact fang it produced.
 *
 * <p>A fang this encounter never marked runs exactly as vanilla does. A marked fang asks the encounter's own
 * predicate before every native damage pass, and the encounter may withdraw that authority at any moment - which is
 * what makes an abandoned batch harmless even before its entities are gone. The mark is written once: a fang can
 * never be re-bound to another cast, and a released fang can never be re-armed.</p>
 */
public interface TacticalEvokerFangsAccess {

    /** Bind this fang to the one encounter cast that really produced it. Throws when it is already bound. */
    void tactical$bindFangHitGuard(Predicate<LivingEntity> hitGuard);

    /**
     * Withdraw every authority of this fang: from now on it may hurt nobody.
     *
     * <p>Idempotent, and it does not unmark the fang: a withdrawn fang still belongs to the encounter's cast and is
     * still removed by it - it simply refuses damage for the few ticks between withdrawal and removal.</p>
     */
    void tactical$releaseFangHitGuard();

    /** Whether this fang belongs to an encounter's cast rather than to a wild native cast. */
    boolean tactical$isEncounterFang();
}
