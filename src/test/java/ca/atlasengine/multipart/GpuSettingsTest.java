package ca.atlasengine.multipart;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GpuSettingsTest {
    @Test void valuesRoundTripAndRejectNonsense() {
        double detail = GpuSettings.getDetailDistance(), cull = GpuSettings.getCullDistance(),
                bytes = GpuSettings.getModelBytesPerSecond();
        long budget = GpuSettings.getFitBudgetMicros();
        try {
            GpuSettings.setDetailDistance(48);
            GpuSettings.setCullDistance(0);
            GpuSettings.setModelBytesPerSecond(2500);
            GpuSettings.setFitBudgetMicros(5000);
            assertEquals(48, GpuSettings.getDetailDistance());
            assertEquals(0, GpuSettings.getCullDistance());
            assertEquals(2500, GpuSettings.getModelBytesPerSecond());
            assertEquals(5000, GpuSettings.getFitBudgetMicros());
            assertThrows(IllegalArgumentException.class, () -> GpuSettings.setDetailDistance(-1));
            assertThrows(IllegalArgumentException.class, () -> GpuSettings.setCullDistance(Double.NaN));
            assertThrows(IllegalArgumentException.class, () -> GpuSettings.setModelBytesPerSecond(Double.POSITIVE_INFINITY));
            assertThrows(IllegalArgumentException.class, () -> GpuSettings.setFitBudgetMicros(-1));
        } finally {
            GpuSettings.setDetailDistance(detail);
            GpuSettings.setCullDistance(cull);
            GpuSettings.setModelBytesPerSecond(bytes);
            GpuSettings.setFitBudgetMicros(budget);
        }
    }

    @Test void aModelsOwnDetailDistanceWinsOverTheOneForAll() {
        double detail = GpuSettings.getDetailDistance();
        var model = new GenericModelImpl() {
            @Override public String getId() { return "none"; }
        };
        try {
            GpuSettings.setDetailDistance(48);
            assertEquals(48, model.getDetailDistance());
            model.setDetailDistance(64);
            assertEquals(64, model.getDetailDistance());
            model.setDetailDistance(0);
            assertEquals(0, model.getDetailDistance());
            assertThrows(IllegalArgumentException.class, () -> model.setDetailDistance(Double.NaN));
        } finally {
            GpuSettings.setDetailDistance(detail);
        }
    }
}
