package ru.miacomsoft.step_dor;

/**
 * Настройки ESP32-датчика.
 * Команда записи: B=4;D=5.0;U=2000;P=4;R=0
 */
public class SensorConfig {
    public int    bladesCount = 4;     // B — количество лопастей
    public float  diameterCm  = 5.0f;  // D — диаметр крыльчатки, см
    public int    debounceUs  = 2000;  // U — антидребезг, мкс
    public int    sensorPin   = 4;     // P — GPIO датчика
    public boolean resetDistance = false; // R — сброс дистанции (1)

    public SensorConfig() {}

    public SensorConfig(int bladesCount, float diameterCm,
                        int debounceUs, int sensorPin, boolean resetDistance) {
        this.bladesCount   = bladesCount;
        this.diameterCm    = diameterCm;
        this.debounceUs    = debounceUs;
        this.sensorPin     = sensorPin;
        this.resetDistance = resetDistance;
    }

    /** Строка команды для записи в характеристику конфигурации. */
    public String toCommandString() {
        return "B=" + bladesCount
                + ";D=" + String.format(java.util.Locale.US, "%.2f", diameterCm)
                + ";U=" + debounceUs
                + ";P=" + sensorPin
                + ";R=" + (resetDistance ? 1 : 0);
    }

    /** Разбор ответа/текущих настроек: "B=4;D=5.0;U=2000;P=4;" */
    public static SensorConfig fromString(String text) {
        SensorConfig c = new SensorConfig();
        if (text == null || text.isEmpty()) return c;

        String[] parts = text.split(";");
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String key = part.substring(0, eq).trim();
            String val = part.substring(eq + 1).trim();
            try {
                switch (key) {
                    case "B" -> c.bladesCount = Integer.parseInt(val);
                    case "D" -> c.diameterCm  = Float.parseFloat(val);
                    case "U" -> c.debounceUs  = Integer.parseInt(val);
                    case "P" -> c.sensorPin   = Integer.parseInt(val);
                }
            } catch (NumberFormatException ignored) {}
        }
        return c;
    }

    @Override
    public String toString() {
        return toCommandString();
    }
}