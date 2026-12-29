package ru.miacomsoft.step_dor;

/**
 * Пакет телеметрии от ESP32:
 * RPM=..;SPD=..;KMH=..;DIST=..;PULSES=..
 */
public class TelemetryData {
    public double rpm       = 0.0;
    public double speedMs   = 0.0;
    public double speedKmh  = 0.0;
    public double distanceM = 0.0;
    public long   pulses    = 0L;

    public TelemetryData() {}

    public TelemetryData(double rpm, double speedMs, double speedKmh,
                         double distanceM, long pulses) {
        this.rpm       = rpm;
        this.speedMs   = speedMs;
        this.speedKmh  = speedKmh;
        this.distanceM = distanceM;
        this.pulses    = pulses;
    }

    /** Разбор строки вида "RPM=12.3;SPD=0.045;KMH=0.16;DIST=1.234;PULSES=98". */
    public static TelemetryData parse(String text) {
        TelemetryData d = new TelemetryData();
        if (text == null || text.isEmpty()) return d;

        String[] parts = text.split(";");
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String key = part.substring(0, eq).trim();
            String val = part.substring(eq + 1).trim();
            try {
                switch (key) {
                    case "RPM"    -> d.rpm       = Double.parseDouble(val);
                    case "SPD"    -> d.speedMs   = Double.parseDouble(val);
                    case "KMH"    -> d.speedKmh  = Double.parseDouble(val);
                    case "DIST"   -> d.distanceM = Double.parseDouble(val);
                    case "PULSES" -> d.pulses    = Long.parseLong(val);
                }
            } catch (NumberFormatException ignored) {
                // Пропускаем битое поле
            }
        }
        return d;
    }

    @Override
    public String toString() {
        return String.format(java.util.Locale.US,
                "Telemetry{rpm=%.1f, speedMs=%.3f, speedKmh=%.2f, dist=%.3f, pulses=%d}",
                rpm, speedMs, speedKmh, distanceM, pulses);
    }
}