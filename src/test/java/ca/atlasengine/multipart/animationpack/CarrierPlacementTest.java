package ca.atlasengine.multipart.animationpack;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The client skips an entity whose chunk section it never built, and it never builds sections
 * buried in solid ground. The GPU carrier therefore has to stay in the model's own section.
 */
class CarrierPlacementTest {
    @Test
    void carrierStaysInTheModelsSection() {
        for (double y : new double[]{-64, -63.5, -0.001, 0, 0.5, 15.999, 16, 64, 64.25, 70, 79.999, 319}) {
            for (double wanted : new double[]{0, 2.25, 10, 30}) {
                double drop = GpuPoseStreamer.carrierDrop(y, wanted);
                assertTrue(drop >= 0 && drop <= wanted, y + " " + wanted);
                assertEquals(Math.floor(y / 16), Math.floor((y - drop) / 16), y + " " + wanted);
            }
        }
    }

    @Test
    void modelOnAThickFloorKeepsItsCarrierAtItsFeet() {
        assertEquals(0, GpuPoseStreamer.carrierDrop(64, 12));
        assertEquals(0.5, GpuPoseStreamer.carrierDrop(64.5, 12));
    }

    @Test
    void carrierGoesAsLowAsWantedWhenTheSectionHasRoom() {
        assertEquals(12, GpuPoseStreamer.carrierDrop(78, 12));
        assertEquals(6, GpuPoseStreamer.carrierDrop(70, 12));
    }
}
