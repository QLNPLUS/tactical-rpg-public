package com.tactical.neoforge.battle;

import java.util.UUID;

/**
 * Marks one exact vex as a child this encounter really summoned, for as long as it exists.
 *
 * <p>A summoned vex is a battle-transient body: its authority, its owner and its limited life are this encounter's,
 * so it is never written into a save and never handed to another encounter's normal recruitment. A wild vex nobody
 * marked answers every question exactly as vanilla does, which is what keeps the two apart.</p>
 *
 * <p>The mark is written once and lives on the instance, not on an id: a same-UUID respawn, a restored entity or a
 * look-alike child is a different body and must not inherit this encounter's authority. It is deliberately
 * irreversible - there is no "give the mark back" step, because a body this encounter has not yet really removed
 * must never become savable again, and every cleanup order that tried to release the mark before a removal that
 * could still fail would leave exactly that window open.</p>
 */
public interface TacticalSummonedVexAccess {

    /** Bind this exact vex to the one encounter whose turn summoned it. Throws when it is already bound. */
    void tactical$bindSummonMark(UUID encounterId);

    /** Whether this vex was summoned by an encounter rather than born in the world. */
    boolean tactical$isEncounterSummon();

    /** The encounter this vex was summoned by, or null when it was never marked. */
    UUID tactical$summonEncounterId();
}
