package dev.local.sharebridge;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import java.util.Random;

/**
 * Quiet backdrop behind the radar: a soft purple gradient with drifting dots that link up with thin lines
 * when they come near each other. Motion is slow and wandering (no pattern), colours stay low-contrast so the
 * device bubbles on top remain the focus. Animates only while visible on screen.
 */
final class ConstellationView extends View {
    private static final int PURPLE = 0x7B3AEB;
    private static final int LAVENDER = 0xB69CFF;

    private final M3 m;
    private final Random rnd = new Random();
    private final Paint bgPaint = new Paint();
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float[] x, y, vx, vy, size, phase;
    private int count;
    private long last;
    private float dim = 0f, dimTarget = 0f; // 1 = receiving off: fainter
    private final boolean still;

    ConstellationView(Context c, M3 m) {
        super(c);
        this.m = m;
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(m.dp(0.8f));
        float scale = Settings.Global.getFloat(c.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        still = scale == 0f; // "remove animations" accessibility setting
    }

    void setReceiving(boolean on) {
        dimTarget = on ? 0f : 1f;
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        if (w == 0 || h == 0) return;
        // soft purple wash, strongest around the middle, melting into the page colour at the edges
        int mid = m.dark ? 0x2A1A52 : 0xEFE7FF;
        bgPaint.setShader(new LinearGradient(0, 0, 0, h,
                new int[] {m.bg, 0xFF000000 | mid, 0xFF000000 | mix(mid, m.bg, 0.35f), m.bg},
                new float[] {0f, 0.35f, 0.75f, 1f}, Shader.TileMode.CLAMP));
        int glow = m.dark ? 0x553A8C : 0xD9C8FF;
        glowPaint.setShader(new RadialGradient(w / 2f, h / 2f, Math.max(w, h) * 0.55f,
                new int[] {(0x90 << 24) | glow, 0x00000000 | glow}, null, Shader.TileMode.CLAMP));

        float area = (w / (float) m.dp(1)) * (h / (float) m.dp(1));
        count = Math.max(18, Math.min(46, (int) (area / 9000f)));
        x = new float[count];
        y = new float[count];
        vx = new float[count];
        vy = new float[count];
        size = new float[count];
        phase = new float[count];
        for (int i = 0; i < count; i++) {
            x[i] = rnd.nextFloat() * w;
            y[i] = rnd.nextFloat() * h;
            double a = rnd.nextDouble() * Math.PI * 2;
            float s = m.dp(5 + rnd.nextFloat() * 9); // px per second: slow drift
            vx[i] = (float) Math.cos(a) * s;
            vy[i] = (float) Math.sin(a) * s;
            size[i] = m.dp(1.2f + rnd.nextFloat() * 1.6f);
            phase[i] = rnd.nextFloat() * 6.28f;
        }
        last = 0;
    }

    private static int mix(int a, int b, float t) {
        int r = (int) (((a >> 16) & 0xFF) * (1 - t) + ((b >> 16) & 0xFF) * t);
        int g = (int) (((a >> 8) & 0xFF) * (1 - t) + ((b >> 8) & 0xFF) * t);
        int bl = (int) ((a & 0xFF) * (1 - t) + (b & 0xFF) * t);
        return (r << 16) | (g << 8) | bl;
    }

    private void step(float dt, float w, float h) {
        float maxV = m.dp(16), minV = m.dp(4);
        float margin = m.dp(12);
        for (int i = 0; i < count; i++) {
            // random wander: nudge the heading a little each frame
            vx[i] += (rnd.nextFloat() - 0.5f) * m.dp(14) * dt;
            vy[i] += (rnd.nextFloat() - 0.5f) * m.dp(14) * dt;
            float sp = (float) Math.hypot(vx[i], vy[i]);
            if (sp > maxV) {
                vx[i] *= maxV / sp;
                vy[i] *= maxV / sp;
            } else if (sp < minV && sp > 0) {
                vx[i] *= minV / sp;
                vy[i] *= minV / sp;
            }
            x[i] += vx[i] * dt;
            y[i] += vy[i] * dt;
            // wrap around softly just outside the edges
            if (x[i] < -margin) x[i] = w + margin;
            else if (x[i] > w + margin) x[i] = -margin;
            if (y[i] < -margin) y[i] = h + margin;
            else if (y[i] > h + margin) y[i] = -margin;
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        if (count == 0) return;
        long now = SystemClock.uptimeMillis();
        float dt = last == 0 ? 0 : Math.min(0.05f, (now - last) / 1000f);
        last = now;
        if (!still) step(dt, w, h);
        dim += (dimTarget - dim) * Math.min(1f, dt * 3f);

        c.drawRect(0, 0, w, h, bgPaint);
        glowPaint.setAlpha((int) (255 * (1 - 0.6f * dim)));
        c.drawRect(0, 0, w, h, glowPaint);

        float strength = 1 - 0.6f * dim;
        int lineRgb = m.dark ? LAVENDER : PURPLE;
        float linkDist = m.dp(110);
        float link2 = linkDist * linkDist;
        int maxLineA = m.dark ? 70 : 55;
        for (int i = 0; i < count; i++) {
            for (int j = i + 1; j < count; j++) {
                float dx = x[i] - x[j], dy = y[i] - y[j];
                float d2 = dx * dx + dy * dy;
                if (d2 > link2) continue;
                float k = 1 - (float) Math.sqrt(d2) / linkDist;
                int a = (int) (maxLineA * k * k * strength * edgeFade(x[i], y[i], w, h));
                if (a <= 0) continue;
                line.setColor((a << 24) | lineRgb);
                c.drawLine(x[i], y[i], x[j], y[j], line);
            }
        }
        float t = now / 1000f;
        int maxDotA = m.dark ? 150 : 120;
        for (int i = 0; i < count; i++) {
            float twinkle = 0.7f + 0.3f * (float) Math.sin(t * 0.9f + phase[i]);
            int a = (int) (maxDotA * twinkle * strength * edgeFade(x[i], y[i], w, h));
            dot.setColor((a << 24) | lineRgb);
            c.drawCircle(x[i], y[i], size[i], dot);
        }

        if (isShown() && (!still || Math.abs(dimTarget - dim) > 0.01f)) postInvalidateOnAnimation();
    }

    /** Fade dots and lines out near the top and bottom so the backdrop has no hard edge. */
    private float edgeFade(float px, float py, float w, float h) {
        float band = h * 0.14f;
        float f = 1f;
        if (py < band) f = Math.max(0f, py / band);
        else if (py > h - band) f = Math.max(0f, (h - py) / band);
        return f;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        last = 0;
        postInvalidateOnAnimation();
    }

    @Override
    protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        if (visibility == VISIBLE) {
            last = 0;
            postInvalidateOnAnimation();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) {
            last = 0;
            postInvalidateOnAnimation();
        }
    }
}
