package ru.miacomsoft.stepdor_android;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class SensorConfigTest {

    @Test
    public void buildsCommandForFirmware() {
        SensorConfig config = new SensorConfig(8, 12.5f, 3000, 7, true);

        assertEquals("B=8;D=12.50;U=3000;P=7;R=1", config.toCommandString());
    }

    @Test
    public void parsesConfigurationResponse() {
        SensorConfig config = SensorConfig.fromString(
                "B=6;D=7.25;U=2500;P=5;");

        assertEquals(6, config.bladesCount);
        assertEquals(7.25f, config.diameterCm, 0.0001f);
        assertEquals(2500, config.debounceUs);
        assertEquals(5, config.sensorPin);
        assertFalse(config.resetDistance);
    }

    @Test
    public void usesJavaCompatibleDefaults() {
        SensorConfig config = SensorConfig.fromString(null);

        assertEquals(4, config.bladesCount);
        assertEquals(5.0f, config.diameterCm, 0.0001f);
        assertEquals(2000, config.debounceUs);
        assertEquals(4, config.sensorPin);
    }

    @Test
    public void parsesResetFlagFromWriteCommand() {
        SensorConfig config = SensorConfig.fromString(
                "B=4;D=5.00;U=2000;P=4;R=1");

        assertEquals(4, config.bladesCount);
        assertEquals("B=4;D=5.00;U=2000;P=4;R=1", config.toCommandString());
    }
}
