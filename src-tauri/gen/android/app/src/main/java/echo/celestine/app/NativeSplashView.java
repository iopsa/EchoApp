package echo.celestine.app;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;

/**
 * Native earliest-window splash. MainActivity installs this view
 * synchronously in onCreate (before the first frame is drawn and
 * while the WebView is still INVISIBLE), so the approved twin-card
 * animation is the loading screen itself -- never an overlay that
 * appears after the app UI is already open. The view background is
 * transparent; the activity window background (theme) provides the
 * plain light/dark backdrop and covers the UI underneath.
 *
 * Animation matches the approved preview: two equal cards jump from
 * the sides, bounce, merge and settle in the exact overlapping icon
 * position (white/front lower-left, purple/back upper-right), the
 * orbit ring's back arc stays hidden behind the cards while the
 * front (lower) arc is visible in front, and the ring dashes travel
 * so the ring reads as rotating.
 */
public class NativeSplashView extends View {
    private static final long CYCLE_MS = 1600L;

    // Keyframes from the approved splash-preview.html (dp offsets
    // from stage center, rotation degrees, scale).
    private static final float[] TIMES =
            {0f, .20f, .38f, .48f, .58f, .78f, .90f, 1f};
    private static final float[][] WHITE = {
            {-72, 34, -10, 1f}, {-52, -38, 2, 1.04f},
            {-22, 18, 4, 1.06f}, {-22, 24, 4, .97f},
            {-22, 18, 4, 1f}, {-22, 18, 4, 1f},
            {-52, -30, 0, 1.03f}, {-72, 34, -10, 1f}};
    private static final float[][] PURPLE = {
            {74, -6, 10, 1f}, {54, -58, 0, 1.04f},
            {24, -20, 3, 1.06f}, {24, -14, 3, .97f},
            {24, -20, 3, 1f}, {24, -20, 3, 1f},
            {54, -50, 2, 1.03f}, {74, -6, 10, 1f}};

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean dark;
    private final boolean reducedMotion;
    private final long startedAt = SystemClock.uptimeMillis();
    private boolean running = true;

    public NativeSplashView(Context context) {
        super(context);
        int night = context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        dark = night == Configuration.UI_MODE_NIGHT_YES;
        float scale = 1f;
        try {
            scale = Settings.Global.getFloat(
                    context.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        } catch (Throwable ignored) {}
        reducedMotion = scale == 0f;
        setBackgroundColor(Color.TRANSPARENT);
        setContentDescription("Loading EchoApp");
    }

    public void stop() {
        running = false;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        postInvalidateOnAnimation();
    }

    @Override
    protected void onDetachedFromWindow() {
        running = false;
        super.onDetachedFromWindow();
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private static float[] sample(float[][] frames, float t) {
        for (int i = 1; i < TIMES.length; i++) {
            if (t <= TIMES[i]) {
                float span = TIMES[i] - TIMES[i - 1];
                float local = span <= 0 ? 0 : (t - TIMES[i - 1]) / span;
                // Smoothstep easing approximates the preview's
                // cubic-bezier(.45,0,.35,1) closely enough.
                float e = local * local * (3f - 2f * local);
                float[] a = frames[i - 1], b = frames[i];
                return new float[]{
                        a[0] + (b[0] - a[0]) * e,
                        a[1] + (b[1] - a[1]) * e,
                        a[2] + (b[2] - a[2]) * e,
                        a[3] + (b[3] - a[3]) * e};
            }
        }
        return frames[frames.length - 1].clone();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f - dp(28);
        long elapsed = SystemClock.uptimeMillis() - startedAt;
        float t = reducedMotion ? .68f
                : (elapsed % CYCLE_MS) / (float) CYCLE_MS;

        // Ground shadow.
        paint.reset();
        paint.setAntiAlias(true);
        paint.setColor(dark ? Color.argb(120, 0, 0, 0)
                : Color.argb(42, 15, 23, 42));
        float shadowScale = .86f + .14f * (float) Math.cos(t * Math.PI * 2);
        canvas.drawOval(new RectF(cx - dp(55) * shadowScale, cy + dp(96),
                cx + dp(55) * shadowScale, cy + dp(110)), paint);

        drawOrbit(canvas, cx, cy, elapsed, false);
        float[] purple = sample(PURPLE, t);
        float[] white = sample(WHITE, t);
        drawCard(canvas, cx, cy, purple, true);
        drawCard(canvas, cx, cy, white, false);
        drawOrbit(canvas, cx, cy, elapsed, true);
        drawSparkle(canvas, cx - dp(92), cy - dp(88), t);

        // Title + subtitle, matching the approved splash text.
        paint.reset();
        paint.setAntiAlias(true);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setColor(dark ? Color.rgb(243, 244, 246)
                : Color.rgb(15, 23, 42));
        paint.setTextSize(dp(28));
        paint.setFakeBoldText(true);
        canvas.drawText("EchoApp", cx, cy + dp(168), paint);
        paint.setFakeBoldText(false);
        paint.setTextSize(dp(14));
        paint.setColor(dark ? Color.rgb(156, 163, 175)
                : Color.rgb(100, 116, 139));
        canvas.drawText("Loading apps…", cx, cy + dp(194), paint);

        if (running && !reducedMotion) postInvalidateOnAnimation();
    }

    private void drawOrbit(Canvas canvas, float cx, float cy,
                           long elapsed, boolean front) {
        canvas.save();
        canvas.translate(cx, cy + dp(14));
        canvas.rotate(-16f);
        // Back arc = upper half (hidden behind cards, drawn first);
        // front arc = lower half (visible in front, drawn last).
        if (front) {
            canvas.clipRect(-dp(170), 0, dp(170), dp(120));
        } else {
            canvas.clipRect(-dp(170), -dp(120), dp(170), 0);
        }
        paint.reset();
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(3.5f));
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setColor(front ? Color.argb(242, 139, 108, 255)
                : Color.argb(230, 124, 92, 255));
        float phase = reducedMotion ? 0
                : -(elapsed % 2400L) / 2400f * dp(234);
        paint.setPathEffect(new DashPathEffect(
                new float[]{dp(120), dp(34), dp(46), dp(34)}, phase));
        canvas.drawOval(new RectF(-dp(134), -dp(54), dp(134), dp(54)),
                paint);
        canvas.restore();
    }

    private void drawCard(Canvas canvas, float cx, float cy,
                          float[] frame, boolean purple) {
        float size = dp(96);
        canvas.save();
        canvas.translate(cx + dp(frame[0]), cy + dp(frame[1]));
        canvas.rotate(frame[2]);
        canvas.scale(frame[3], frame[3]);
        RectF rect = new RectF(-size / 2, -size / 2, size / 2, size / 2);

        // Soft shadow under the card.
        paint.reset();
        paint.setAntiAlias(true);
        paint.setColor(Color.argb(dark ? 110 : 46, 15, 23, 42));
        RectF shadow = new RectF(rect);
        shadow.offset(0, dp(10));
        canvas.drawRoundRect(shadow, dp(28), dp(28), paint);

        paint.reset();
        paint.setAntiAlias(true);
        if (purple) {
            paint.setShader(new LinearGradient(rect.left, rect.top,
                    rect.right, rect.bottom,
                    Color.rgb(167, 139, 250), Color.rgb(109, 40, 255),
                    Shader.TileMode.CLAMP));
        } else if (dark) {
            paint.setColor(Color.WHITE);
        } else {
            // Light mode: front card dark gray-blackish so it stays
            // visible (approved theme adaptation).
            paint.setColor(Color.rgb(43, 43, 51));
        }
        canvas.drawRoundRect(rect, dp(28), dp(28), paint);
        paint.setShader(null);

        // Eyes.
        paint.setColor(purple || !dark ? Color.WHITE
                : Color.rgb(23, 20, 31));
        canvas.drawCircle(-dp(14), -dp(24), dp(6.5f), paint);
        canvas.drawCircle(dp(14), -dp(24), dp(6.5f), paint);
        canvas.restore();
    }

    private void drawSparkle(Canvas canvas, float x, float y, float t) {
        float pulse = reducedMotion ? 1f
                : .8f + .45f * (float) Math.abs(Math.sin(t * Math.PI));
        float r = dp(13) * pulse;
        Path star = new Path();
        star.moveTo(x, y - r);
        star.quadTo(x, y, x + r, y);
        star.quadTo(x, y, x, y + r);
        star.quadTo(x, y, x - r, y);
        star.quadTo(x, y, x, y - r);
        star.close();
        paint.reset();
        paint.setAntiAlias(true);
        paint.setColor(Color.argb(230, 167, 139, 250));
        canvas.drawPath(star, paint);
    }
}
