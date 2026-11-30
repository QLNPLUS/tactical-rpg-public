package com.tactical.neoforge.battle;

/**
 * The spell-casting pose one controlled illager borrows, expressed with no inaccessible vanilla type.
 *
 * <p>Vanilla keeps this state in a protected counter and in a synched byte whose value is an inner enum this mod
 * cannot name. A battle holds its units under {@code NoAI}, which is exactly the state in which
 * {@code SpellcasterIllager.customServerAiStep} never runs - so the encounter owns the countdown and, at its end,
 * the cleared byte. Nothing else of the body's spell casting is touched.</p>
 */
public interface TacticalSpellcasterAccess {

    /** The ticks of spell casting pose this body still has, as the server really counts them. */
    int tactical$spellCastingTicks();

    /** Write that counter, for the pose countdown a {@code NoAI} battle owns. */
    void tactical$spellCastingTicks(int ticks);

    /** Whether this body is casting a spell right now, read the server's own way. */
    boolean tactical$castingSpell();

    /** Clear the pose: the counter at zero and the synched spell id back to "none", as vanilla's own stop does. */
    void tactical$clearSpellPose();
}
