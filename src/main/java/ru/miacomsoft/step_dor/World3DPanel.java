package ru.miacomsoft.step_dor;

import javax.swing.*;
import java.awt.*;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;

public class World3DPanel extends JPanel {

    // ===== Цвета (как в веб-версии) =====
    private static final Color BG            = new Color(0x000500);
    private static final Color GRID_COLOR    = new Color(0x00FF00);
    private static final Color PILLAR_COLOR  = new Color(0x00FF88);
    private static final Color BLADE_COLOR   = new Color(0x00AA55);
    private static final Color HUB_COLOR     = new Color(0x00FF00);

    // ===== Камера / проекция =====
    private static final double FOV_DEG      = 65.0;
    private static final double NEAR         = 0.1;
    private static final double FOG_DENSITY  = 0.025;

    private static final double CAM_X        = 0.0;
    private static final double CAM_Z        = 8.0;
    private static final double CAM_Y_BASE   = 1.8;
    private static final double LOOK_Y       = 1.2;
    private static final double LOOK_Z       = -20.0;

    // ===== Сетка пола =====
    private static final double GRID_CELL    = 2.0;   // шаг сетки, м
    private static final double GRID_HALF    = 100.0; // полуразмер поля, м
    private static final int    GRID_LINES   = (int) (GRID_HALF / GRID_CELL); // 50

    // ===== Столбы вдоль трассы =====
    private static final int    PILLAR_COUNT   = 20;
    private static final double PILLAR_SPACING = 8.0;
    private static final double PILLAR_WRAP    = PILLAR_COUNT * PILLAR_SPACING; // 160
    private static final double PILLAR_HEIGHT  = 2.5;
    private static final double PILLAR_X       = 4.5;
    private static final double PILLAR_WIDTH   = 0.15;

    // ===== Крыльчатка (слева внизу) =====
    private static final double ROTOR_X        = -1.9;
    private static final double ROTOR_Y        = 0.85;
    private static final double ROTOR_Z        = 5.2;
    private static final double ROTOR_SCALE    = 0.75;
    private static final double HUB_RADIUS     = 0.18 * ROTOR_SCALE;
    private static final double BLADE_INNER    = 0.10 * ROTOR_SCALE;
    private static final double BLADE_OUTER    = 1.00 * ROTOR_SCALE;
    private static final double BLADE_WIDTH    = 0.08 * ROTOR_SCALE;

    // ===== Состояние симуляции =====
    private volatile double targetSpeed = 0.0; // м/с из BLE
    private double currentSpeed = 0.0;         // сглаженная скорость
    private double gridOffsetZ = 0.0;          // смещение сетки по Z (mod GRID_CELL)
    private double rotorAngle = 0.0;           // угол поворота крыльчатки
    private double simTimeMs = 0.0;            // время симуляции, мс

    private final double[] pillarZ = new double[PILLAR_COUNT];

    // Параметры текущего кадра камеры
    private double camY = CAM_Y_BASE;
    private double sinPitch = 0.0;
    private double cosPitch = 1.0;

    private long lastNanos;
    private final Timer timer;

    public World3DPanel() {
        setBackground(BG);
        setDoubleBuffered(true);
        setPreferredSize(new Dimension(1024, 700));

        for (int i = 0; i < PILLAR_COUNT; i++) {
            pillarZ[i] = -i * PILLAR_SPACING;
        }

        updateCameraBasis();
        lastNanos = System.nanoTime();

        timer = new Timer(16, e -> tick()); // ~60 FPS
        timer.setCoalesce(true);
        timer.start();
    }

    /** Остановить таймер анимации (при закрытии окна). */
    public void shutdown() {
        timer.stop();
    }

    /** Установить целевую линейную скорость (м/с) из телеметрии BLE. */
    public void setTargetSpeed(double speedMs) {
        this.targetSpeed = (Double.isFinite(speedMs) && speedMs > 0) ? speedMs : 0.0;
    }

    // ===================== Симуляция =====================

    private void tick() {
        long now = System.nanoTime();
        double dt = Math.min((now - lastNanos) / 1e9, 0.1);
        lastNanos = now;
        if (dt <= 0) return;

        simTimeMs += dt * 1000.0;

        // Плавное сглаживание скорости
        currentSpeed += (targetSpeed - currentSpeed) * Math.min(dt * 5.0, 1.0);

        // Перемещение сетки и столбов навстречу камере
        double move = currentSpeed * dt;
        gridOffsetZ = (gridOffsetZ + move) % GRID_CELL;

        for (int i = 0; i < PILLAR_COUNT; i++) {
            pillarZ[i] += move;
            if (pillarZ[i] > 10.0) pillarZ[i] -= PILLAR_WRAP;
        }

        // Вращение крыльчатки
        rotorAngle += currentSpeed * dt * 4.0;

        // Лёгкое покачивание камеры
        camY = CAM_Y_BASE + Math.sin(simTimeMs * 0.002) * 0.05 * Math.min(currentSpeed, 1.0);
        updateCameraBasis();

        repaint();
    }

    private void updateCameraBasis() {
        double dy = camY - LOOK_Y;
        double dz = CAM_Z - LOOK_Z;
        double pitch = Math.atan2(dy, dz); // положительный = взгляд вниз
        sinPitch = Math.sin(pitch);
        cosPitch = Math.cos(pitch);
    }

    // ===================== Проекция =====================

    /**
     * Перевод мировой точки в координаты камеры.
     * Возвращает {xCam, yCam, depth}, где depth > 0 — перед камерой.
     */
    private double[] toCam(double x, double y, double z) {
        double dx = x - CAM_X;
        double dy = y - camY;
        double dz = z - CAM_Z;

        double xc = dx;
        double yc = dy * cosPitch - dz * sinPitch;
        double depth = -dy * sinPitch - dz * cosPitch;
        return new double[]{xc, yc, depth};
    }

    private boolean projectPoint(int w, int h, double f,
                                 double x, double y, double z,
                                 double[] out) {
        double[] c = toCam(x, y, z);
        if (c[2] <= NEAR) return false;
        out[0] = w * 0.5 + f * (c[0] / c[2]);
        out[1] = h * 0.5 - f * (c[1] / c[2]);
        out[2] = c[2];
        return true;
    }

    /** Затухание цвета в тумане по глубине (аналог THREE.FogExp2). */
    private static Color fogged(Color c, double depth) {
        double k = Math.exp(-(FOG_DENSITY * depth) * (FOG_DENSITY * depth));
        int r = (int) Math.round(BG.getRed()   + (c.getRed()   - BG.getRed())   * k);
        int g = (int) Math.round(BG.getGreen() + (c.getGreen() - BG.getGreen()) * k);
        int b = (int) Math.round(BG.getBlue()  + (c.getBlue()  - BG.getBlue())  * k);
        return new Color(clamp8(r), clamp8(g), clamp8(b));
    }

    private static int clamp8(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }

    /**
     * Рисует 3D-отрезок с отсечением по ближней плоскости.
     * strokeWidthWorld — толщина в мировых единицах (масштабируется перспективой).
     */
    private void drawLine3D(Graphics2D g, int w, int h, double f,
                            double x1, double y1, double z1,
                            double x2, double y2, double z2,
                            Color color, double strokeWidthWorld) {
        double[] a = toCam(x1, y1, z1);
        double[] b = toCam(x2, y2, z2);

        if (a[2] <= NEAR && b[2] <= NEAR) return;

        if (a[2] <= NEAR) {
            double t = (NEAR - a[2]) / (b[2] - a[2]);
            a[0] += (b[0] - a[0]) * t;
            a[1] += (b[1] - a[1]) * t;
            a[2] = NEAR;
        }
        if (b[2] <= NEAR) {
            double t = (NEAR - b[2]) / (a[2] - b[2]);
            b[0] += (a[0] - b[0]) * t;
            b[1] += (a[1] - b[1]) * t;
            b[2] = NEAR;
        }

        double sx1 = w * 0.5 + f * (a[0] / a[2]);
        double sy1 = h * 0.5 - f * (a[1] / a[2]);
        double sx2 = w * 0.5 + f * (b[0] / b[2]);
        double sy2 = h * 0.5 - f * (b[1] / b[2]);

        double depth = (a[2] + b[2]) * 0.5;
        double px = strokeWidthWorld * f / Math.max(depth, NEAR);
        float stroke = (float) Math.max(1.0, Math.min(px, 80.0));

        g.setColor(fogged(color, depth));
        g.setStroke(new BasicStroke(stroke, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER));
        g.draw(new Line2D.Double(sx1, sy1, sx2, sy2));
    }

    // ===================== Отрисовка кадра =====================

    @Override
    protected void paintComponent(Graphics g0) {
        super.paintComponent(g0);
        Graphics2D g = (Graphics2D) g0;
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);

        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        g.setColor(BG);
        g.fillRect(0, 0, w, h);

        // Фокусное расстояние в пикселях
        double f = (h * 0.5) / Math.tan(Math.toRadians(FOV_DEG * 0.5));

        // 1. Сетка пола
        drawGrid(g, w, h, f);

        // 2. Столбы дальше крыльчатки — рисуем до неё
        for (int i = 0; i < PILLAR_COUNT; i++) {
            double z = pillarZ[i];
            if (z < CAM_Z - NEAR && z < ROTOR_Z) {
                drawPillar(g, w, h, f, i);
            }
        }

        // 3. Крыльчатка
        drawRotor(g, w, h, f);

        // 4. Столбы ближе крыльчатки — рисуем поверх неё
        for (int i = 0; i < PILLAR_COUNT; i++) {
            double z = pillarZ[i];
            if (z < CAM_Z - NEAR && z >= ROTOR_Z) {
                drawPillar(g, w, h, f, i);
            }
        }
    }

    private void drawGrid(Graphics2D g, int w, int h, double f) {
        // Линии вдоль X (постоянный z), «бегут» навстречу камере
        for (int k = -GRID_LINES; k <= GRID_LINES; k++) {
            double z = k * GRID_CELL + gridOffsetZ;
            if (z >= CAM_Z - NEAR) continue;
            if (z < -GRID_HALF) continue;
            drawLine3D(g, w, h, f,
                    -GRID_HALF, 0, z,
                    GRID_HALF, 0, z,
                    GRID_COLOR, 0.020);
        }

        // Линии вдоль Z (постоянный x) — статичны по X, тянутся вдаль
        for (int k = -GRID_LINES; k <= GRID_LINES; k++) {
            double x = k * GRID_CELL;
            drawLine3D(g, w, h, f,
                    x, 0, -GRID_HALF,
                    x, 0, CAM_Z - NEAR,
                    GRID_COLOR, 0.020);
        }
    }

    private void drawPillar(Graphics2D g, int w, int h, double f, int index) {
        double z = pillarZ[index];
        double x = (index % 2 == 0) ? -PILLAR_X : PILLAR_X;
        drawLine3D(g, w, h, f,
                x, 0, z,
                x, PILLAR_HEIGHT, z,
                PILLAR_COLOR, PILLAR_WIDTH);
    }

    private void drawRotor(Graphics2D g, int w, int h, double f) {
        double[] pc = new double[3];
        if (!projectPoint(w, h, f, ROTOR_X, ROTOR_Y, ROTOR_Z, pc)) return;

        double cx = pc[0];
        double cy = pc[1];
        double depth = pc[2];

        // Ступица
        double hubPx = Math.max(1.5, HUB_RADIUS * f / depth);
        g.setColor(fogged(HUB_COLOR, depth));
        g.fill(new Ellipse2D.Double(cx - hubPx, cy - hubPx, hubPx * 2, hubPx * 2));

        // 4 лопасти, вращающиеся вокруг оси Z (навстречу камере)
        float bladeStroke = (float) Math.max(2.0, BLADE_WIDTH * f / depth);
        g.setStroke(new BasicStroke(bladeStroke, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(fogged(BLADE_COLOR, depth));

        for (int i = 0; i < 4; i++) {
            double a = rotorAngle + i * Math.PI / 2.0;
            double ca = Math.cos(a);
            double sa = Math.sin(a);

            double x1 = ROTOR_X + ca * BLADE_INNER;
            double y1 = ROTOR_Y + sa * BLADE_INNER;
            double x2 = ROTOR_X + ca * BLADE_OUTER;
            double y2 = ROTOR_Y + sa * BLADE_OUTER;

            double[] p1 = new double[3];
            double[] p2 = new double[3];
            if (projectPoint(w, h, f, x1, y1, ROTOR_Z, p1)
                    && projectPoint(w, h, f, x2, y2, ROTOR_Z, p2)) {
                g.draw(new Line2D.Double(p1[0], p1[1], p2[0], p2[1]));
            }
        }
    }
}