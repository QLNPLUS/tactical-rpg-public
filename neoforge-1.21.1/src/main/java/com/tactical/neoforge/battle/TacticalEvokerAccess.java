package com.tactical.neoforge.battle;

import net.minecraft.world.entity.ai.goal.Goal;

/**
 * The one native goal an encounter borrows from an Evoker, kept on that exact body.
 *
 * <p>The goal class is package-private, so it cannot be named from this mod. It is therefore captured exactly where
 * vanilla creates it - its own constructor - and stored on the evoker. That object is the one the native selector
 * holds: no look-alike goal is created, no goal is added, removed or ticked through this seam, and a body whose
 * selector no longer holds it answers "not installed" so a running cast can never keep driving an object the body
 * no longer owns.</p>
 */
public interface TacticalEvokerAccess {

    /** Remember the fang spell goal that body really installed, from the goal's own constructor. */
    void tactical$setFangGoal(Goal goal);

    /** That body's real native fang goal, or null when this mod cannot prove one. */
    Goal tactical$fangGoal();

    /** Whether that captured goal is still the very object in this body's own goal selector. */
    boolean tactical$fangGoalInstalled();

    /** Remember the vex summon goal that body really installed, from the goal's own constructor. */
    void tactical$setSummonGoal(Goal goal);

    /** That body's real native summon goal, or null when this mod cannot prove one. */
    Goal tactical$summonGoal();

    /** Whether that captured summon goal is still the very object in this body's own goal selector. */
    boolean tactical$summonGoalInstalled();
}
