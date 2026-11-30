package com.tactical.neoforge.battle.ai;

/**
 * Prefer the Evoker's native vex summon while the encounter can take children, then its native fang spell.
 *
 * <p>The order is this ruleset's decision, not vanilla's: a summon brings independent roster seats and action bars
 * into the fight, so an evoker that still has room for children spends its turn on that first and only falls back to
 * the fangs when the slots, the ground or the goal are gone. Both actions are the body's own vanilla goals - this
 * adapter only chooses which one this turn asks for.</p>
 */
public final class EvokerTacticalAi implements TacticalMobAi {
    private final GenericMeleeAi fallback = new GenericMeleeAi();

    @Override
    public AiAction planTurn(AiContext context) {
        if (context.evokerSummonReady()) return AiAction.evokerSummonVex();
        return context.evokerFangsReady() ? AiAction.evokerFangs() : fallback.planTurn(context);
    }

    @Override
    public AiAction afterMovement(AiContext context) {
        if (context.evokerSummonReady()) return AiAction.evokerSummonVex();
        return context.evokerFangsReady() ? AiAction.evokerFangs() : fallback.afterMovement(context);
    }
}
