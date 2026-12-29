package ru.miacomsoft.stepdor_android;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class TelemetryDataTest {

    @Test
    public void parsesFirmwareTelemetryLine() {
        TelemetryData data = TelemetryData.parse(
                "RPM=120.5;SPD=1.234;KMH=4.44;DIST=12.345;PULSES=12345");

        assertEquals(120.5, data.rpm, 0.0001);
        assertEquals(1.234, data.speedMs, 0.0001);
        assertEquals(4.44, data.speedKmh, 0.0001);
        assertEquals(12.345, data.distanceM, 0.0001);
        assertEquals(12345L, data.pulses);
    }

    @Test
    public void ignoresMissingAndMalformedFields() {
        TelemetryData data = TelemetryData.parse(
                "RPM=abc;SPD=0.500;BROKEN;DIST=2.5;PULSES=not-a-number");

        assertEquals(0.0, data.rpm, 0.0001);
        assertEquals(0.500, data.speedMs, 0.0001);
        assertEquals(2.5, data.distanceM, 0.0001);
        assertEquals(0L, data.pulses);
    }

    @Test
    public void returnsZeroesForEmptyInput() {
        TelemetryData data = TelemetryData.parse("");

        assertEquals(0.0, data.rpm, 0.0001);
        assertEquals(0L, data.pulses);
    }
}
