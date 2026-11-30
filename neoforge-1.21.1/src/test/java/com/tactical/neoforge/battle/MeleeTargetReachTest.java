package com.tactical.neoforge.battle;

import com.tactical.core.grid.GridPos;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The target side of melee: a real body that reaches a neighbouring cell counts as adjacent even when its own
 * foot cell is further away, while a diagonal or a second cell away is still refused.
 *
 * <p>Nothing here asks a world or an entity: the rule is pure geometry on one real body box, which is exactly
 * the part the encounter re-asks of the live target before it commits an attack.</p>
 */
class MeleeTargetReachTest {
    /** Cell (10, 64, -10): its box is x [10,11], y [64,65], z [-10,-9]. */
    private static final GridPos ORIGIN = new GridPos(10, 64, -10);

    /** A one-cell-wide body (0.6 across) with feet at that point. */
    private static AABB small(double x, double y, double z) {
        return new AABB(x - 0.3D, y, z - 0.3D, x + 0.3D, y + 1.8D, z + 0.3D);
    }

    /** A size 4 slime: 2.08 blocks wide and tall, centred on that point. */
    private static AABB wide(double x, double y, double z) {
        return new AABB(x - 1.04D, y, z - 1.04D, x + 1.04D, y + 2.08D, z + 1.04D);
    }

    @Test void anOrdinaryBodyInTheNextCellIsAdjacent() {
        assertTrue(BodyGeometry.touchesAdjacentCell(ORIGIN, small(11.5D, 64.0D, -9.5D)));
        assertTrue(BodyGeometry.touchesAdjacentCell(ORIGIN, small(9.5D, 64.0D, -9.5D)));
        assertTrue(BodyGeometry.touchesAdjacentCell(ORIGIN, small(10.5D, 64.0D, -8.5D)));
        assertTrue(BodyGeometry.touchesAdjacentCell(ORIGIN, small(10.5D, 64.0D, -10.5D)));
    }

    @Test void aDiagonalBodyTouchesNoOrthogonalNeighbour() {
        assertFalse(BodyGeometry.touchesAdjacentCell(ORIGIN, small(11.5D, 64.0D, -8.5D)));
        assertFalse(BodyGeometry.touchesAdjacentCell(ORIGIN, small(9.5D, 64.0D, -11.5D)));
    }

    @Test void aBodyACellFurtherAwayStaysOutOfReach() {
        assertFalse(BodyGeometry.touchesAdjacentCell(ORIGIN, small(12.5D, 64.0D, -9.5D)));
        assertFalse(BodyGeometry.touchesAdjacentCell(ORIGIN, small(10.5D, 64.0D, -7.5D)));
    }

    @Test void aWideBodyWhoseFootCellIsTwoCellsAwayStillReachesTheNeighbour() {
        // Feet cell (12, 64, -10); its 2.08-wide body starts at 11.46 and covers the neighbour at x [11,12].
        assertTrue(BodyGeometry.touchesAdjacentCell(ORIGIN, wide(12.5D, 64.0D, -9.5D)));
    }

    @Test void aWideBodyThreeCellsAwayIsRefused() {
        // Feet cell (13, 64, -10); the body starts at 12.46 and never reaches the neighbour x [11,12].
        assertFalse(BodyGeometry.touchesAdjacentCell(ORIGIN, wide(13.5D, 64.0D, -9.5D)));
    }

    @Test void oneCellUpIsAdjacentAndTwoCellsUpIsNot() {
        assertTrue(BodyGeometry.touchesAdjacentCell(ORIGIN, small(11.5D, 65.0D, -9.5D)));
        assertTrue(BodyGeometry.touchesAdjacentCell(ORIGIN, small(11.5D, 63.0D, -9.5D)));
        assertFalse(BodyGeometry.touchesAdjacentCell(ORIGIN, small(11.5D, 66.0D, -9.5D)));
        // A 1.8-tall body two cells below still puts its top into the cell directly beneath the actor; the rule
        // asks the box, so that is a real touch rather than an arithmetic distance.
        assertTrue(BodyGeometry.touchesAdjacentCell(ORIGIN, small(11.5D, 62.0D, -9.5D)));
    }

    @Test void aMissingCellOrBoxIsNeverAdjacent() {
        assertFalse(BodyGeometry.touchesAdjacentCell(null, small(11.5D, 64.0D, -9.5D)));
        assertFalse(BodyGeometry.touchesAdjacentCell(ORIGIN, null));
        assertFalse(BodyGeometry.touchesAdjacentCell(ORIGIN, new AABB(0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 0.0D)));
    }
}
