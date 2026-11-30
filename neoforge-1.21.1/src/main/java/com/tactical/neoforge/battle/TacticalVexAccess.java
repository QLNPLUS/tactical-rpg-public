package com.tactical.neoforge.battle;

import net.minecraft.world.entity.ai.goal.Goal;

/**
 * The one native goal a vex this encounter holds really owns, plus the narrow frame door its own movement needs.
 *
 * <p>The charge goal and the slide controller are package-private vanilla objects, so this seam exists for exactly
 * two facts: which {@code VexChargeAttackGoal} that body really installed, and whether this mod is currently driving
 * that exact body's own server frame. Nothing else of the creature is read or written here - no goal is added,
 * removed or ticked by the selector, and a body this encounter does not hold never sees this seam answered
 * differently from vanilla.</p>
 */
public interface TacticalVexAccess {

    /** Remember the charge goal that body really installed, from the goal's own constructor. */
    void tactical$setChargeGoal(Goal goal);

    /** That body's real native charge goal, or null when this mod cannot prove one. */
    Goal tactical$chargeGoal();

    /** Whether that captured goal is still the very object in this body's own goal selector. */
    boolean tactical$chargeGoalInstalled();
}
