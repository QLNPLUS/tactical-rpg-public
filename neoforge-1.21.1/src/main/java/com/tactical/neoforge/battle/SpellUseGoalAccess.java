package com.tactical.neoforge.battle;

/**
 * The two counters vanilla's {@code SpellcasterUseSpellGoal} owns, exposed for the one thing an encounter needs:
 * proving that the goal it borrowed really charged, and giving that charge back exactly as it was.
 *
 * <p>{@code attackWarmupDelay} is the whole native warmup arithmetic and {@code nextAttackTickCount} is vanilla's own
 * "do not cast again before" stamp. A battle that admits a wild caster mid-charge clears both here, so the body
 * starts this encounter's own timeline instead of inheriting half of somebody else's.</p>
 */
public interface SpellUseGoalAccess {

    /** The goal's own warmup counter, as vanilla counts it down. */
    int tactical$warmupDelay();

    /** The goal's own "next attack" stamp, in that body's {@code tickCount}. */
    int tactical$nextAttackTick();

    /** Write both counters, for an admission that takes a wild caster out of its old spell. */
    void tactical$resetCounters(int warmupDelay, int nextAttackTick);
}
