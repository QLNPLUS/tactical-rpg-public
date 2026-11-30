package com.tactical.neoforge.battle.ai;

/**
 * Prefer the vex's own native charge, then keep the encounter's ordinary flight approach and bite.
 *
 * <p>The order is this ruleset's decision, not vanilla's: vanilla schedules the charge randomly and for free, while
 * an encounter spends one main action on it, so it is only chosen when that action can really be taken - an opponent
 * in the charge band, a free aerial channel to the contact point and an affordable quote. Everything else falls back
 * to the flying approach and the native melee this family already had, so a vex whose charge is refused is still a
 * vex that closes in and bites instead of standing still.</p>
 */
public final class VexTacticalAi implements TacticalMobAi {
    private final GenericMeleeAi fallback = new GenericMeleeAi();

    @Override
    public AiAction planTurn(AiContext context) {
        return context.vexChargeReady() ? AiAction.vexCharge() : fallback.planTurn(context);
    }

    @Override
    public AiAction afterMovement(AiContext context) {
        return context.vexChargeReady() ? AiAction.vexCharge() : fallback.afterMovement(context);
    }
}
