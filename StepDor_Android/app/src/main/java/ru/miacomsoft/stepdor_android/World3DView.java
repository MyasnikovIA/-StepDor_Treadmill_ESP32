package ru.miacomsoft.stepdor_android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;

import java.util.Random;

/**
 * Бесконечная 3D-трасса в ущелье.
 *
 * Основа (сетка пола, столбы, проекция, туман) перенесена из Java-версии.
 * Для беговой дорожки добавлены:
 *  - ускоренное визуальное движение земли;
 *  - процедурные рандомные горы по краям, меняющиеся по мере движения;
 *  - отладочное управление стрелками/WASD и перетаскиванием мышью;
 *  - маленький 2D-эмулятор крыльчатки в самом левом нижнем углу.
 */
public class World3DView extends View {

    // ===== Цвета =====
    private static final int BG = 0xFF000500;
    private static final int GRID_COLOR = 0xFF00FF00;
    private static final int PILLAR_COLOR = 0xFF00FF88;
    private static final int BLADE_COLOR = 0xFF00AA55;
    private static final int HUB_COLOR = 0xFF00FF00;
    private static final int MOUNTAIN_WALL_COLOR = 0xFF00994D;
    private static final int MOUNTAIN_RIDGE_COLOR = 0xFF00FF66;
    private static final int MOUNTAIN_FACE_COLOR = 0xFF001E08;

    // ===== Камера / проекция =====
    private static final double FOV_DEG = 65.0;
    private static final double NEAR = 0.1;
    private static final double FOG_DENSITY = 0.025;

    private static final double CAM_Z = 8.0;
    private static final double CAM_Y_BASE = 1.45;
    private static final double LOOK_Y = 0.45;
    private static final double LOOK_Z = -18.0;
    private static final double CAMERA_LATERAL_LIMIT = 3.2;

    /**
     * Ускорение визуального движения относительно реальной скорости ленты.
     * На дорожке 4 км/ч кажется, что человек идёт/бежит, а не парит над сеткой.
     */
    private static final double VISUAL_SPEED_FACTOR = 4.0;

    // ===== Сетка пола =====
    private static final double GRID_CELL = 2.0;
    private static final double GRID_HALF = 100.0;
    private static final int GRID_LINES = (int) (GRID_HALF / GRID_CELL);

    // ===== Столбы вдоль трассы =====
    private static final int PILLAR_COUNT = 20;
    private static final double PILLAR_SPACING = 8.0;
    private static final double PILLAR_WRAP = PILLAR_COUNT * PILLAR_SPACING;
    private static final double PILLAR_HEIGHT = 2.5;
    private static final double PILLAR_X = 4.5;
    private static final double PILLAR_WIDTH = 0.15;
    private static final double PILLAR_NEAR_Z = 10.0;

    // ===== Горы-стены ущелья =====
    private static final int RIDGE_COUNT = 26;
    private static final double RIDGE_SPACING = 9.0;
    private static final double RIDGE_WRAP = RIDGE_COUNT * RIDGE_SPACING;
    // Колонна уходит на дальний край только после того, как целиком
    // скрылась за камерой. Иначе ближние секции стенки пропадали бы раньше.
    private static final double RIDGE_NEAR_Z = CAM_Z + RIDGE_SPACING * 2.0;
    private static final double CANYON_INNER_X = 6.2;
    private static final double MOUNTAIN_MIN_HEIGHT = 4.0;
    private static final double MOUNTAIN_HEIGHT_RANGE = 17.0;

    // ===== Отладочное движение =====
    private static final double TOUCH_FORWARD_MAX = 4.0;
    private static final double TOUCH_STRAFE_MAX = 2.5;
    private static final double DEBUG_INPUT_LIMIT_FORWARD = 6.0;
    private static final double DEBUG_INPUT_LIMIT_STRAFE = 4.0;
    private static final float TOUCH_RANGE_DP = 90.0f;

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
    private float touchRangePx;
    private boolean touchMoved;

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
    private boolean running;
    private boolean animationRequested;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path fillPath = new Path();
    private final double[] clipInX = new double[8];
    private final double[] clipInY = new double[8];
    private final double[] clipInZ = new double[8];
    private final double[] clipOutX = new double[8];
    private final double[] clipOutY = new double[8];
    private final double[] clipOutZ = new double[8];

    private final Choreographer.FrameCallback frameCallback =
            new Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    if (!running) {
                        return;
                    }
                    tick(frameTimeNanos);
                    invalidate();
                    Choreographer.getInstance().postFrameCallback(this);
                }
            };

    public World3DView(Context context) {
        super(context);
        init();
    }

    public World3DView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public World3DView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        setBackgroundColor(BG);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setClickable(true);

        paint.setStyle(Paint.Style.STROKE);
        for (int i = 0; i < PILLAR_COUNT; i++) {
            pillarZ[i] = PILLAR_NEAR_Z - i * PILLAR_SPACING;
        }
        for (int i = 0; i < RIDGE_COUNT; i++) {
            MountainColumn column = new MountainColumn();
            column.z = RIDGE_NEAR_Z - i * RIDGE_SPACING;
            randomizeMountain(column);
            mountains[i] = column;
        }

        updateCameraBasis();
        lastNanos = System.nanoTime();
        touchRangePx = TOUCH_RANGE_DP * getResources().getDisplayMetrics().density;
    }

    /** Запуск анимации (вызывается Activity в onResume). */
    public void startAnimationLoop() {
        animationRequested = true;
        if (running) {
            return;
        }
        running = true;
        lastNanos = System.nanoTime();
        Choreographer.getInstance().postFrameCallback(frameCallback);
    }

    /** Остановка анимации (вызывается Activity в onPause/onDestroy). */
    public void stopAnimationLoop() {
        animationRequested = false;
        running = false;
        Choreographer.getInstance().removeFrameCallback(frameCallback);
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

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (animationRequested) {
            startAnimationLoop();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        running = false;
        Choreographer.getInstance().removeFrameCallback(frameCallback);
        super.onDetachedFromWindow();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                requestFocus();
                touchStartX = event.getX();
                touchStartY = event.getY();
                touchRangePx = Math.max(
                        TOUCH_RANGE_DP * getResources().getDisplayMetrics().density, 1f);
                touching = true;
                touchMoved = false;
                setDebugInput(0.0, 0.0);
                return true;

            case MotionEvent.ACTION_MOVE:
                if (!touching) {
                    return true;
                }
                float dx = event.getX() - touchStartX;
                float dy = event.getY() - touchStartY;
                if (Math.abs(dx) > 4f || Math.abs(dy) > 4f) {
                    touchMoved = true;
                }
                double forward = clamp(-dy / touchRangePx, -1.0, 1.0)
                        * TOUCH_FORWARD_MAX;
                double strafe = clamp(dx / touchRangePx, -1.0, 1.0)
                        * TOUCH_STRAFE_MAX;
                setDebugInput(forward, strafe);
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (touching) {
                    touching = false;
                    setDebugInput(0.0, 0.0);
                    if (!touchMoved) {
                        performClick();
                    }
                }
                return true;

            default:
                return super.onTouchEvent(event);
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    // ===================== Кадр =====================

    private void tick(long now) {
        double dt = Math.min((now - lastNanos) / 1e9, 0.1);
        lastNanos = now;
        if (dt <= 0) {
            return;
        }

        simTimeMs += dt * 1000.0;

        // Плавное сглаживание скорости дорожки и отладочного ввода
        currentSpeed += (targetSpeed - currentSpeed) * Math.min(dt * 5.0, 1.0);
        currentDebugForward += (debugForward - currentDebugForward)
                * Math.min(dt * 8.0, 1.0);
        currentDebugStrafe += (debugStrafe - currentDebugStrafe)
                * Math.min(dt * 8.0, 1.0);

        double visualSpeed = currentSpeed * VISUAL_SPEED_FACTOR + currentDebugForward;
        double move = visualSpeed * dt;

        // При движении курсором/клавиатурой дистанция тоже растёт.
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

    // ===================== Проекция =====================

    /** Затухание цвета в тумане по глубине (аналог THREE.FogExp2). */
    private static int foggedColor(int color, double depth) {
        double k = Math.exp(-(FOG_DENSITY * depth) * (FOG_DENSITY * depth));
        int bgR = (BG >> 16) & 0xFF;
        int bgG = (BG >> 8) & 0xFF;
        int bgB = BG & 0xFF;
        int r = (int) Math.round(bgR + (((color >> 16) & 0xFF) - bgR) * k);
        int g = (int) Math.round(bgG + (((color >> 8) & 0xFF) - bgG) * k);
        int b = (int) Math.round(bgB + ((color & 0xFF) - bgB) * k);
        return Color.rgb(clamp8(r), clamp8(g), clamp8(b));
    }

    private static int clamp8(int value) {
        return value < 0 ? 0 : Math.min(value, 255);
    }

    private static double clamp(double value, double min, double max) {
        return value < min ? min : Math.min(value, max);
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
        if (index >= clipOutX.length) {
            return index;
        }
        clipOutX[index] = x;
        clipOutY[index] = y;
        clipOutZ[index] = z;
        return index + 1;
    }

    /**
     * Рисует 3D-отрезок с отсечением по ближней плоскости.
     * strokeWidthWorld — толщина в мировых единицах (масштабируется перспективой).
     */
    private void drawLine3D(Canvas canvas, int w, int h, double f,
                            double x1, double y1, double z1,
                            double x2, double y2, double z2,
                            int color, double strokeWidthWorld) {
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

        if (adepth <= NEAR && bdepth <= NEAR) {
            return;
        }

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

        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(foggedColor(color, depth));
        paint.setStrokeWidth(stroke);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStrokeJoin(Paint.Join.MITER);
        canvas.drawLine((float) sx1, (float) sy1, (float) sx2, (float) sy2, paint);
    }

    // ===================== Отрисовка кадра =====================

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }

        canvas.drawColor(BG);

        double f = (h * 0.5) / Math.tan(Math.toRadians(FOV_DEG * 0.5));

        // 1. Сетка пола
        drawGrid(canvas, w, h, f);

        // 2. Стены ущелья
        drawMountains(canvas, w, h, f);

        // 3. Столбы вдоль трассы
        drawPillars(canvas, w, h, f);

        // 4. Маленький эмулятор крыльчатки в левом нижнем углу
        drawMiniRotor(canvas, h);
    }

    private void drawGrid(Canvas canvas, int w, int h, double f) {
        for (int k = -GRID_LINES; k <= GRID_LINES; k++) {
            double z = k * GRID_CELL + gridOffsetZ;
            if (z >= CAM_Z - NEAR) {
                continue;
            }
            if (z < -GRID_HALF) {
                continue;
            }
            drawLine3D(canvas, w, h, f,
                    -GRID_HALF, 0, z,
                    GRID_HALF, 0, z,
                    GRID_COLOR, 0.020);
        }

        for (int k = -GRID_LINES; k <= GRID_LINES; k++) {
            double x = k * GRID_CELL;
            drawLine3D(canvas, w, h, f,
                    x, 0, -GRID_HALF,
                    x, 0, CAM_Z - NEAR,
                    GRID_COLOR, 0.020);
        }
    }

    private void drawPillars(Canvas canvas, int w, int h, double f) {
        for (int i = 0; i < PILLAR_COUNT; i++) {
            double z = pillarZ[i];
            if (z >= CAM_Z - NEAR) {
                continue;
            }
            double x = (i % 2 == 0) ? -PILLAR_X : PILLAR_X;
            drawLine3D(canvas, w, h, f,
                    x, 0, z,
                    x, PILLAR_HEIGHT, z,
                    PILLAR_COLOR, PILLAR_WIDTH);
        }
    }

    private void drawMountains(Canvas canvas, int w, int h, double f) {
        // Сначала собираем сегменты и сортируем их от дальних к ближним,
        // чтобы ближние склоны перекрывали дальние.
        int count = 0;
        for (int i = 0; i < RIDGE_COUNT; i++) {
            MountainColumn a = mountains[i];
            MountainColumn b = mountains[(i + 1) % RIDGE_COUNT];

            if (Math.abs(a.z - b.z) > RIDGE_SPACING * 1.5) {
                continue;
            }
            if (a.z >= CAM_Z - NEAR && b.z >= CAM_Z - NEAR) {
                continue;
            }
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
            drawMountainSide(canvas, w, h, f, a, b, true);
            drawMountainSide(canvas, w, h, f, a, b, false);
        }
    }

    private void drawMountainSide(Canvas canvas, int w, int h, double f,
                                  MountainColumn a, MountainColumn b,
                                  boolean left) {
        double baseA = left ? a.leftInnerX : a.rightInnerX;
        double baseB = left ? b.leftInnerX : b.rightInnerX;
        double peakA = left ? a.leftPeakX : a.rightPeakX;
        double peakB = left ? b.leftPeakX : b.rightPeakX;
        double heightA = left ? a.leftHeight : a.rightHeight;
        double heightB = left ? b.leftHeight : b.rightHeight;

        // Заполненная грань стены. Полигон отсекается по ближней плоскости,
        // поэтому не пропадает целиком, пока видна хотя бы его часть.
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
                    fillPath.moveTo((float) sx, (float) sy);
                } else {
                    fillPath.lineTo((float) sx, (float) sy);
                }
                depthSum += depth;
            }
            fillPath.close();
            double faceDepth = depthSum / clipped;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(foggedColor(MOUNTAIN_FACE_COLOR, faceDepth));
            canvas.drawPath(fillPath, paint);
        }

        // Основание ущелья
        drawLine3D(canvas, w, h, f,
                baseA, 0, a.z, baseB, 0, b.z,
                MOUNTAIN_WALL_COLOR, 0.028);

        // Подъёмы от основания к вершинам
        drawLine3D(canvas, w, h, f,
                baseA, 0, a.z, peakA, heightA, a.z,
                MOUNTAIN_WALL_COLOR, 0.020);
        drawLine3D(canvas, w, h, f,
                baseB, 0, b.z, peakB, heightB, b.z,
                MOUNTAIN_WALL_COLOR, 0.020);

        // Хребет
        drawLine3D(canvas, w, h, f,
                peakA, heightA, a.z, peakB, heightB, b.z,
                MOUNTAIN_RIDGE_COLOR, 0.038);

        // Диагональ, образующая два треугольника на склоне
        drawLine3D(canvas, w, h, f,
                peakA, heightA, a.z, baseB, 0, b.z,
                MOUNTAIN_WALL_COLOR, 0.018);
    }

    /**
     * Маленькая 2D-крыльчатка в левом нижнем углу. Размер примерно в 5 раз
     * меньше прежней 3D-крыльчатки, положение фиксировано у самого угла.
     */
    private void drawMiniRotor(Canvas canvas, int h) {
        float density = getResources().getDisplayMetrics().density;
        float radius = h * 0.039f;
        float margin = 7f * density;
        float cx = margin + radius;
        float cy = h - margin - radius;

        float hubRadius = radius * 0.18f;
        float bladeInner = radius * 0.10f;
        float bladeWidth = Math.max(2.2f, radius * 0.085f);

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(HUB_COLOR);
        canvas.drawCircle(cx, cy, hubRadius, paint);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(bladeWidth);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setColor(BLADE_COLOR);

        for (int i = 0; i < 4; i++) {
            double angle = rotorAngle + i * Math.PI / 2.0;
            float ca = (float) Math.cos(angle);
            float sa = (float) Math.sin(angle);
            canvas.drawLine(
                    cx + ca * bladeInner,
                    cy + sa * bladeInner,
                    cx + ca * radius,
                    cy + sa * radius,
                    paint);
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
