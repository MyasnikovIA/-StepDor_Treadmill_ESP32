package ru.miacomsoft.step_dor;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.util.Random;

/**
 * Бесконечная 3D-трасса в ущелье (desktop-порт World3DView из Android-версии).
 *
 * Перенесены:
 *  - ускоренное визуальное движение земли;
 *  - процедурные горы-стены ущелья;
 *  - маленький 2D-эмулятор крыльчатки в левом нижнем углу;
 *  - отладочное управление стрелками/WASD (обрабатывается в Main) и мышью;
 *  - дистанция, пройденная отладочным управлением.
 */
public class World3DPanel extends JPanel {

    // ===== Цвета =====
    private static final Color BG                  = new Color(0x000500);
    private static final Color GRID_COLOR          = new Color(0x00FF00);
    private static final Color PILLAR_COLOR        = new Color(0x00FF88);
    private static final Color BLADE_COLOR         = new Color(0x00AA55);
    private static final Color HUB_COLOR           = new Color(0x00FF00);
    private static final Color MOUNTAIN_WALL_COLOR = new Color(0x00994D);
    private static final Color MOUNTAIN_RIDGE_COLOR = new Color(0x00FF66);
    private static final Color MOUNTAIN_FACE_COLOR = new Color(0x001E08);

    // ===== Камера / проекция =====
    private static final double FOV_DEG       = 65.0;
    private static final double NEAR          = 0.1;
    private static final double FOG_DENSITY   = 0.025;

    private static final double CAM_Z             = 8.0;
    private static final double CAM_Y_BASE        = 1.45;
    private static final double LOOK_Y            = 0.45;
    private static final double LOOK_Z            = -18.0;
    private static final double CAMERA_LATERAL_LIMIT = 3.2;

    /**
     * Ускорение визуального движения относительно реальной скорости ленты.
     * На дорожке 4 км/ч кажется, что человек идёт/бежит, а не парит над сеткой.
     */
    private static final double VISUAL_SPEED_FACTOR = 4.0;

    // ===== Сетка пола =====
    private static final double GRID_CELL   = 2.0;
    private static final double GRID_HALF   = 100.0;
    private static final int    GRID_LINES  = (int) (GRID_HALF / GRID_CELL);

    // ===== Столбы вдоль трассы =====
    private static final int    PILLAR_COUNT   = 20;
    private static final double PILLAR_SPACING = 8.0;
    private static final double PILLAR_WRAP    = PILLAR_COUNT * PILLAR_SPACING;
    private static final double PILLAR_HEIGHT  = 2.5;
    private static final double PILLAR_X       = 4.5;
    private static final double PILLAR_WIDTH   = 0.15;
    private static final double PILLAR_NEAR_Z  = 10.0;

    // ===== Горы-стены ущелья =====
    private static final int    RIDGE_COUNT     = 26;
    private static final double RIDGE_SPACING   = 9.0;
    private static final double RIDGE_WRAP      = RIDGE_COUNT * RIDGE_SPACING;
    // Колонна уходит на дальний край только после полного ухода за камеру.
    private static final double RIDGE_NEAR_Z    = CAM_Z + RIDGE_SPACING * 2.0;
    private static final double CANYON_INNER_X  = 6.2;
    private static final double MOUNTAIN_MIN_HEIGHT = 4.0;
    private static final double MOUNTAIN_HEIGHT_RANGE = 17.0;

    // ===== Отладочное движение =====
    private static final double TOUCH_FORWARD_MAX         = 4.0;
    private static final double TOUCH_STRAFE_MAX          = 2.5;
    private static final double DEBUG_INPUT_LIMIT_FORWARD = 6.0;
    private static final double DEBUG_INPUT_LIMIT_STRAFE  = 4.0;
    private static final double TOUCH_RANGE_PX            = 90.0;

    // ===== Состояние анимации =====
    private volatile double targetSpeed = 0.0;
    private double currentSpeed = 0.0;
    private double gridOffsetZ = 0.0;
    private double rotorAngle = 0.0;
    private double simTimeMs = 0.0;
    private final double[] pillarZ = new double[PILLAR_COUNT];

    // ===== Отладочное управление =====
    private volatile double debugForward = 0.0;
    private volatile double debugStrafe = 0.0;
    private double currentDebugForward = 0.0;
    private double currentDebugStrafe = 0.0;
    private volatile double debugDistanceMeters = 0.0;
    private double camX = 0.0;
    private boolean touching;
    private float touchStartX;
    private float touchStartY;

    // ===== Горы =====
    private final MountainColumn[] mountains = new MountainColumn[RIDGE_COUNT];
    private final Random mountainRandom = new Random(0x51EEDL);
    private final int[] mountainOrder = new int[RIDGE_COUNT];
    private final double[] mountainDepth = new double[RIDGE_COUNT];

    // Параметры текущего кадра камеры
    private double camY = CAM_Y_BASE;
    private double sinPitch = 0.0;
    private double cosPitch = 1.0;

    private long lastNanos;
    private final Timer timer;

    private final Path2D.Double fillPath = new Path2D.Double();
    private final double[] clipInX = new double[8];
    private final double[] clipInY = new double[8];
    private final double[] clipInZ = new double[8];
    private final double[] clipOutX = new double[8];
    private final double[] clipOutY = new double[8];
    private final double[] clipOutZ = new double[8];

    public World3DPanel() {
        setBackground(BG);
        setDoubleBuffered(true);
        setPreferredSize(new Dimension(1024, 700));
        setFocusable(true);

        for (int i = 0; i < PILLAR_COUNT; i++) {
            pillarZ[i] = PILLAR_NEAR_Z - i * PILLAR_SPACING;
        }
        for (int i = 0; i < RIDGE_COUNT; i++) {
            MountainColumn column = new MountainColumn();
            column.z = RIDGE_NEAR_Z - i * RIDGE_SPACING;
            randomizeMountain(column);
            mountains[i] = column;
        }

        installMouseControls();

        updateCameraBasis();
        lastNanos = System.nanoTime();

        timer = new Timer(16, e -> tick());
        timer.setCoalesce(true);
        timer.start();
    }

    /** Остановить таймер анимации (при закрытии окна). */
    public void shutdown() {
        timer.stop();
    }

    /** Установить целевую линейную скорость (м/с) из телеметрии. */
    public void setTargetSpeed(double speedMs) {
        this.targetSpeed = (Double.isFinite(speedMs) && speedMs > 0) ? speedMs : 0.0;
    }

    /**
     * Ручное отладочное движение, м/с.
     * forward > 0 — вперёд, strafe > 0 — вправо.
     */
    public void setDebugInput(double forward, double strafe) {
        this.debugForward = clamp(forward,
                -DEBUG_INPUT_LIMIT_FORWARD, DEBUG_INPUT_LIMIT_FORWARD);
        this.debugStrafe = clamp(strafe,
                -DEBUG_INPUT_LIMIT_STRAFE, DEBUG_INPUT_LIMIT_STRAFE);
    }

    public void clearDebugInput() {
        setDebugInput(0.0, 0.0);
    }

    /** Дистанция, пройденная только отладочным управлением, в метрах. */
    public double getDebugDistanceMeters() {
        return debugDistanceMeters;
    }

    public void resetDebugDistance() {
        debugDistanceMeters = 0.0;
    }

    // ===================== Управление мышью =====================

    private void installMouseControls() {
        MouseAdapter mouse = new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                if (!SwingUtilities.isLeftMouseButton(e)) return;
                requestFocusInWindow();
                touchStartX = e.getX();
                touchStartY = e.getY();
                touching = true;
                setDebugInput(0.0, 0.0);
            }

            @Override
            public void mouseDragged(MouseEvent e) {
                if (!touching) return;
                float dx = e.getX() - touchStartX;
                float dy = e.getY() - touchStartY;
                double forward = clamp(-dy / TOUCH_RANGE_PX, -1.0, 1.0)
                        * TOUCH_FORWARD_MAX;
                double strafe = clamp(dx / TOUCH_RANGE_PX, -1.0, 1.0)
                        * TOUCH_STRAFE_MAX;
                setDebugInput(forward, strafe);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                if (touching) {
                    touching = false;
                    setDebugInput(0.0, 0.0);
                }
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
    }

    // ===================== Симуляция =====================

    private void tick() {
        long now = System.nanoTime();
        double dt = Math.min((now - lastNanos) / 1e9, 0.1);
        lastNanos = now;
        if (dt <= 0) return;

        simTimeMs += dt * 1000.0;

        // Плавное сглаживание скорости дорожки и отладочного ввода
        currentSpeed += (targetSpeed - currentSpeed) * Math.min(dt * 5.0, 1.0);
        currentDebugForward += (debugForward - currentDebugForward)
                * Math.min(dt * 8.0, 1.0);
        currentDebugStrafe += (debugStrafe - currentDebugStrafe)
                * Math.min(dt * 8.0, 1.0);

        double visualSpeed = currentSpeed * VISUAL_SPEED_FACTOR + currentDebugForward;
        double move = visualSpeed * dt;

        // При движении мышью/клавиатурой дистанция тоже растёт.
        double manualSpeed = Math.hypot(currentDebugForward, currentDebugStrafe);
        if (manualSpeed > 0.001) {
            debugDistanceMeters += manualSpeed * dt;
        }

        gridOffsetZ = positiveMod(gridOffsetZ + move, GRID_CELL);

        for (int i = 0; i < PILLAR_COUNT; i++) {
            pillarZ[i] += move;
            if (pillarZ[i] > PILLAR_NEAR_Z) {
                pillarZ[i] -= PILLAR_WRAP;
            } else if (pillarZ[i] < PILLAR_NEAR_Z - PILLAR_WRAP) {
                pillarZ[i] += PILLAR_WRAP;
            }
        }

        for (MountainColumn column : mountains) {
            column.z += move;
            boolean wrapped = false;
            if (column.z > RIDGE_NEAR_Z) {
                column.z -= RIDGE_WRAP;
                wrapped = true;
            } else if (column.z < RIDGE_NEAR_Z - RIDGE_WRAP) {
                column.z += RIDGE_WRAP;
                wrapped = true;
            }
            if (wrapped) {
                randomizeMountain(column);
            }
        }

        camX = clamp(camX + currentDebugStrafe * dt,
                -CAMERA_LATERAL_LIMIT, CAMERA_LATERAL_LIMIT);

        // Вращение маленького эмулятора крыльчатки
        rotorAngle += visualSpeed * dt * 4.0;

        // Походное покачивание камеры
        double bobStrength = Math.min(1.0, Math.abs(visualSpeed) / 1.5);
        camY = CAM_Y_BASE + Math.sin(simTimeMs * 0.010) * 0.032 * bobStrength;
        updateCameraBasis();

        repaint();
    }

    private void updateCameraBasis() {
        double dy = camY - LOOK_Y;
        double dz = CAM_Z - LOOK_Z;
        double pitch = Math.atan2(dy, dz);
        sinPitch = Math.sin(pitch);
        cosPitch = Math.cos(pitch);
    }

    private void randomizeMountain(MountainColumn column) {
        column.leftInnerX = -(CANYON_INNER_X + mountainRandom.nextDouble() * 0.7);
        column.rightInnerX = CANYON_INNER_X + mountainRandom.nextDouble() * 0.7;

        column.leftPeakX = column.leftInnerX
                - (1.2 + mountainRandom.nextDouble() * 3.4);
        column.rightPeakX = column.rightInnerX
                + (1.2 + mountainRandom.nextDouble() * 3.4);

        // Большинство пиков средние/высокие, но иногда попадаются «окна»
        // с низкой стеной — ущелье выглядит разнообразнее.
        double leftShape = Math.pow(mountainRandom.nextDouble(), 1.5);
        double rightShape = Math.pow(mountainRandom.nextDouble(), 1.5);
        column.leftHeight = MOUNTAIN_MIN_HEIGHT + leftShape * MOUNTAIN_HEIGHT_RANGE;
        column.rightHeight = MOUNTAIN_MIN_HEIGHT + rightShape * MOUNTAIN_HEIGHT_RANGE;
    }

    private static double positiveMod(double value, double modulus) {
        double result = value % modulus;
        return result < 0 ? result + modulus : result;
    }

    private static double clamp(double value, double min, double max) {
        return value < min ? min : Math.min(value, max);
    }

    // ===================== Проекция =====================

    private static Color foggedColor(Color color, double depth) {
        double k = Math.exp(-(FOG_DENSITY * depth) * (FOG_DENSITY * depth));
        int r = (int) Math.round(BG.getRed() + (color.getRed() - BG.getRed()) * k);
        int g = (int) Math.round(BG.getGreen() + (color.getGreen() - BG.getGreen()) * k);
        int b = (int) Math.round(BG.getBlue() + (color.getBlue() - BG.getBlue()) * k);
        return new Color(clamp8(r), clamp8(g), clamp8(b));
    }

    private static int clamp8(int value) {
        return value < 0 ? 0 : Math.min(value, 255);
    }

    private void setCameraVertex(int index, double x, double y, double z) {
        double dx = x - camX;
        double dy = y - camY;
        double dz = z - CAM_Z;
        clipInX[index] = dx;
        clipInY[index] = dy * cosPitch - dz * sinPitch;
        clipInZ[index] = -dy * sinPitch - dz * cosPitch;
    }

    /**
     * Отсечение выпуклого полигона по ближней плоскости (z >= NEAR).
     * Это не даёт стенкам исчезать, пока часть полигона ещё видна.
     */
    private int clipPolygonNear(int count) {
        int out = 0;
        for (int i = 0; i < count; i++) {
            int j = (i + 1) % count;
            double zi = clipInZ[i];
            double zj = clipInZ[j];
            boolean inI = zi >= NEAR;
            boolean inJ = zj >= NEAR;

            if (inI && inJ) {
                out = addClipVertex(out, clipInX[j], clipInY[j], clipInZ[j]);
            } else if (inI) {
                double t = (NEAR - zi) / (zj - zi);
                out = addClipVertex(out,
                        clipInX[i] + (clipInX[j] - clipInX[i]) * t,
                        clipInY[i] + (clipInY[j] - clipInY[i]) * t,
                        NEAR);
            } else if (inJ) {
                double t = (NEAR - zi) / (zj - zi);
                out = addClipVertex(out,
                        clipInX[i] + (clipInX[j] - clipInX[i]) * t,
                        clipInY[i] + (clipInY[j] - clipInY[i]) * t,
                        NEAR);
                out = addClipVertex(out, clipInX[j], clipInY[j], clipInZ[j]);
            }
        }
        return out;
    }

    private int addClipVertex(int index, double x, double y, double z) {
        if (index >= clipOutX.length) return index;
        clipOutX[index] = x;
        clipOutY[index] = y;
        clipOutZ[index] = z;
        return index + 1;
    }

    /**
     * Рисует 3D-отрезок с отсечением по ближней плоскости.
     * strokeWidthWorld — толщина в мировых единицах (масштабируется перспективой).
     */
    private void drawLine3D(Graphics2D g, int w, int h, double f,
                            double x1, double y1, double z1,
                            double x2, double y2, double z2,
                            Color color, double strokeWidthWorld) {
        double adx = x1 - camX;
        double ady = y1 - camY;
        double adz = z1 - CAM_Z;
        double acx = adx;
        double acy = ady * cosPitch - adz * sinPitch;
        double adepth = -ady * sinPitch - adz * cosPitch;

        double bdx = x2 - camX;
        double bdy = y2 - camY;
        double bdz = z2 - CAM_Z;
        double bcx = bdx;
        double bcy = bdy * cosPitch - bdz * sinPitch;
        double bdepth = -bdy * sinPitch - bdz * cosPitch;

        if (adepth <= NEAR && bdepth <= NEAR) return;

        if (adepth <= NEAR) {
            double t = (NEAR - adepth) / (bdepth - adepth);
            acx += (bcx - acx) * t;
            acy += (bcy - acy) * t;
            adepth = NEAR;
        }
        if (bdepth <= NEAR) {
            double t = (NEAR - bdepth) / (adepth - bdepth);
            bcx += (acx - bcx) * t;
            bcy += (acy - bcy) * t;
            bdepth = NEAR;
        }

        double sx1 = w * 0.5 + f * (acx / adepth);
        double sy1 = h * 0.5 - f * (acy / adepth);
        double sx2 = w * 0.5 + f * (bcx / bdepth);
        double sy2 = h * 0.5 - f * (bcy / bdepth);

        double depth = (adepth + bdepth) * 0.5;
        double px = strokeWidthWorld * f / Math.max(depth, NEAR);
        float stroke = (float) Math.max(1.0, Math.min(px, 80.0));

        g.setColor(foggedColor(color, depth));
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

        double f = (h * 0.5) / Math.tan(Math.toRadians(FOV_DEG * 0.5));

        // 1. Сетка пола
        drawGrid(g, w, h, f);

        // 2. Стены ущелья
        drawMountains(g, w, h, f);

        // 3. Столбы вдоль трассы
        drawPillars(g, w, h, f);

        // 4. Маленький эмулятор крыльчатки в левом нижнем углу
        drawMiniRotor(g, h);
    }

    private void drawGrid(Graphics2D g, int w, int h, double f) {
        for (int k = -GRID_LINES; k <= GRID_LINES; k++) {
            double z = k * GRID_CELL + gridOffsetZ;
            if (z >= CAM_Z - NEAR) continue;
            if (z < -GRID_HALF) continue;
            drawLine3D(g, w, h, f,
                    -GRID_HALF, 0, z,
                    GRID_HALF, 0, z,
                    GRID_COLOR, 0.020);
        }

        for (int k = -GRID_LINES; k <= GRID_LINES; k++) {
            double x = k * GRID_CELL;
            drawLine3D(g, w, h, f,
                    x, 0, -GRID_HALF,
                    x, 0, CAM_Z - NEAR,
                    GRID_COLOR, 0.020);
        }
    }

    private void drawPillars(Graphics2D g, int w, int h, double f) {
        for (int i = 0; i < PILLAR_COUNT; i++) {
            double z = pillarZ[i];
            if (z >= CAM_Z - NEAR) continue;
            double x = (i % 2 == 0) ? -PILLAR_X : PILLAR_X;
            drawLine3D(g, w, h, f,
                    x, 0, z,
                    x, PILLAR_HEIGHT, z,
                    PILLAR_COLOR, PILLAR_WIDTH);
        }
    }

    private void drawMountains(Graphics2D g, int w, int h, double f) {
        int count = 0;
        for (int i = 0; i < RIDGE_COUNT; i++) {
            MountainColumn a = mountains[i];
            MountainColumn b = mountains[(i + 1) % RIDGE_COUNT];

            if (Math.abs(a.z - b.z) > RIDGE_SPACING * 1.5) continue;
            if (a.z >= CAM_Z - NEAR && b.z >= CAM_Z - NEAR) continue;
            mountainOrder[count] = i;
            mountainDepth[count] = (a.z + b.z) * 0.5;
            count++;
        }

        for (int i = 1; i < count; i++) {
            int orderKey = mountainOrder[i];
            double depthKey = mountainDepth[i];
            int j = i - 1;
            while (j >= 0 && mountainDepth[j] > depthKey) {
                mountainOrder[j + 1] = mountainOrder[j];
                mountainDepth[j + 1] = mountainDepth[j];
                j--;
            }
            mountainOrder[j + 1] = orderKey;
            mountainDepth[j + 1] = depthKey;
        }

        for (int n = 0; n < count; n++) {
            int i = mountainOrder[n];
            MountainColumn a = mountains[i];
            MountainColumn b = mountains[(i + 1) % RIDGE_COUNT];
            drawMountainSide(g, w, h, f, a, b, true);
            drawMountainSide(g, w, h, f, a, b, false);
        }
    }

    private void drawMountainSide(Graphics2D g, int w, int h, double f,
                                  MountainColumn a, MountainColumn b,
                                  boolean left) {
        double baseA = left ? a.leftInnerX : a.rightInnerX;
        double baseB = left ? b.leftInnerX : b.rightInnerX;
        double peakA = left ? a.leftPeakX : a.rightPeakX;
        double peakB = left ? b.leftPeakX : b.rightPeakX;
        double heightA = left ? a.leftHeight : a.rightHeight;
        double heightB = left ? b.leftHeight : b.rightHeight;

        setCameraVertex(0, baseA, 0, a.z);
        setCameraVertex(1, peakA, heightA, a.z);
        setCameraVertex(2, peakB, heightB, b.z);
        setCameraVertex(3, baseB, 0, b.z);
        int clipped = clipPolygonNear(4);
        if (clipped >= 3) {
            fillPath.reset();
            double depthSum = 0.0;
            for (int i = 0; i < clipped; i++) {
                double depth = clipOutZ[i];
                double sx = w * 0.5 + f * (clipOutX[i] / depth);
                double sy = h * 0.5 - f * (clipOutY[i] / depth);
                if (i == 0) {
                    fillPath.moveTo(sx, sy);
                } else {
                    fillPath.lineTo(sx, sy);
                }
                depthSum += depth;
            }
            fillPath.closePath();
            double faceDepth = depthSum / clipped;
            g.setColor(foggedColor(MOUNTAIN_FACE_COLOR, faceDepth));
            g.fill(fillPath);
        }

        // Основание ущелья
        drawLine3D(g, w, h, f,
                baseA, 0, a.z, baseB, 0, b.z,
                MOUNTAIN_WALL_COLOR, 0.028);

        // Подъёмы от основания к вершинам
        drawLine3D(g, w, h, f,
                baseA, 0, a.z, peakA, heightA, a.z,
                MOUNTAIN_WALL_COLOR, 0.020);
        drawLine3D(g, w, h, f,
                baseB, 0, b.z, peakB, heightB, b.z,
                MOUNTAIN_WALL_COLOR, 0.020);

        // Хребет
        drawLine3D(g, w, h, f,
                peakA, heightA, a.z, peakB, heightB, b.z,
                MOUNTAIN_RIDGE_COLOR, 0.038);

        // Диагональ, образующая два треугольника на склоне
        drawLine3D(g, w, h, f,
                peakA, heightA, a.z, baseB, 0, b.z,
                MOUNTAIN_WALL_COLOR, 0.018);
    }

    /**
     * Маленькая 2D-крыльчатка в левом нижнем углу. Размер примерно в 5 раз
     * меньше прежней 3D-крыльчатки.
     */
    private void drawMiniRotor(Graphics2D g, int h) {
        float radius = h * 0.039f;
        float margin = 7f;
        float cx = margin + radius;
        float cy = h - margin - radius;

        float hubRadius = radius * 0.18f;
        float bladeInner = radius * 0.10f;
        float bladeWidth = Math.max(2.2f, radius * 0.085f);

        g.setColor(HUB_COLOR);
        g.fill(new Ellipse2D.Float(cx - hubRadius, cy - hubRadius,
                hubRadius * 2f, hubRadius * 2f));

        g.setStroke(new BasicStroke(bladeWidth,
                BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(BLADE_COLOR);

        for (int i = 0; i < 4; i++) {
            double angle = rotorAngle + i * Math.PI / 2.0;
            float ca = (float) Math.cos(angle);
            float sa = (float) Math.sin(angle);
            g.draw(new Line2D.Float(
                    cx + ca * bladeInner,
                    cy + sa * bladeInner,
                    cx + ca * radius,
                    cy + sa * radius));
        }
    }

    private static final class MountainColumn {
        double z;
        double leftInnerX;
        double leftPeakX;
        double leftHeight;
        double rightInnerX;
        double rightPeakX;
        double rightHeight;
    }
}
