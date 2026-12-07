package dev.local.sharebridge;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import dev.local.sharebridge.core.Endpoint;
import java.util.ArrayList;
import java.util.List;

/** "This phone" in the middle, nearby devices around it on rings, with a soft scanning pulse. */
final class RadarView extends View {
    interface OnDeviceClick {
        void onClick(NearbyDevices.Device d);
    }

    private final M3 m;
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint label = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint status = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Drawable phone, laptop, tablet, check;
    private List<NearbyDevices.Device> devices = new ArrayList<>();
    private final List<float[]> hit = new ArrayList<>();
    private boolean scanning = true;
    private OnDeviceClick click;
    private String centerLabel;

    RadarView(Context c, M3 m) {
        super(c);
        this.m = m;
        centerLabel = c.getString(R.string.this_device);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(m.dp(1));
        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeWidth(m.dp(3.5f));
        arc.setStrokeCap(Paint.Cap.ROUND);
        label.setTextAlign(Paint.Align.CENTER);
        label.setTypeface(M3.REGULAR);
        label.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13, getResources().getDisplayMetrics()));
        label.setColor(m.onSurface);
        status.setTextAlign(Paint.Align.CENTER);
        status.setTypeface(M3.MEDIUM);
        status.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12, getResources().getDisplayMetrics()));
        phone = c.getDrawable(R.drawable.ic_phone).mutate();
        laptop = c.getDrawable(R.drawable.ic_laptop).mutate();
        tablet = c.getDrawable(R.drawable.ic_tablet).mutate();
        check = c.getDrawable(R.drawable.ic_check).mutate();
    }

    void setDevices(List<NearbyDevices.Device> list) {
        devices = list;
        invalidate();
    }

    void setScanning(boolean s) {
        scanning = s;
        invalidate();
    }

    // ---- receiving on/off animation (0 = on, 1 = off)
    private static final long OFF_ANIM_MS = 560;
    private boolean receivingKnown;
    private boolean receivingOn = true;
    private float offFrom, offTo;
    private long offAnimStart;

    /** Animates this phone "powering down" (receiving off) or back up. */
    void setReceiving(boolean on) {
        if (receivingKnown && on == receivingOn) return;
        long now = SystemClock.uptimeMillis();
        if (!receivingKnown) {
            offFrom = offTo = on ? 0 : 1;
        } else {
            offFrom = currentOff(now);
            offTo = on ? 0 : 1;
            offAnimStart = now;
        }
        receivingKnown = true;
        receivingOn = on;
        invalidate();
    }

    private float offProgress(long now) {
        return Math.min(1f, (now - offAnimStart) / (float) OFF_ANIM_MS);
    }

    private float currentOff(long now) {
        float p = offProgress(now);
        float e = p < 0.5f ? 4 * p * p * p : 1 - (float) Math.pow(-2 * p + 2, 3) / 2; // ease in-out cubic
        return offFrom + (offTo - offFrom) * e;
    }

    private static int blend(int a, int b, float t) {
        int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        return 0xFF000000 | ((int) (ar + (br - ar) * t) << 16) | ((int) (ag + (bg - ag) * t) << 8)
                | (int) (ab + (bb - ab) * t);
    }

    void setOnDeviceClick(OnDeviceClick c) { click = c; }

    void setCenterLabel(String s) {
        centerLabel = s;
        invalidate();
    }

    @Override
    protected void onMeasure(int w, int h) {
        int width = MeasureSpec.getSize(w);
        int height = MeasureSpec.getMode(h) == MeasureSpec.UNSPECIFIED ? width : MeasureSpec.getSize(h);
        setMeasuredDimension(width, Math.min(height, (int) (width * 1.1f)));
    }

    private Drawable iconFor(int type) {
        return type == Endpoint.TYPE_LAPTOP ? laptop : type == Endpoint.TYPE_TABLET ? tablet : phone;
    }

    private void drawIcon(Canvas c, Drawable d, float cx, float cy, int sizePx, int tint) {
        d.setTint(tint);
        d.setBounds((int) (cx - sizePx / 2f), (int) (cy - sizePx / 2f), (int) (cx + sizePx / 2f), (int) (cy + sizePx / 2f));
        d.draw(c);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        float cx = w / 2f, cy = h / 2f;
        float R = Math.min(w, h) / 2f - m.dp(20);
        long now = SystemClock.uptimeMillis();

        float off = currentOff(now);
        boolean offAnimating = offProgress(now) < 1f;

        // rings (dim and draw in slightly as the phone powers down)
        ring.setStrokeWidth(m.dp(1));
        ring.setColor((m.outline & 0x00FFFFFF) | ((int) (0x2E * (1 - 0.55f * off)) << 24));
        for (float f : new float[] {0.36f, 0.68f, 1f}) c.drawCircle(cx, cy, R * f * (1 - 0.05f * off), ring);

        // waves while visible to others; they fade out when receiving is off
        if (scanning && off < 1f) {
            for (int k = 0; k < 2; k++) {
                float t = ((now + k * 1300) % 2600) / 2600f;
                float r = R * (0.18f + 0.82f * t);
                int alpha = (int) (60 * (1 - t) * (1 - off));
                fill.setColor((m.primary & 0x00FFFFFF) | (alpha << 24));
                c.drawCircle(cx, cy, r, fill);
            }
        }

        float meR = m.dp(36);
        // transition ring: collapses into the phone when turning off, bursts out when turning on
        if (offAnimating) {
            float p = offProgress(now);
            float travel = offTo > offFrom ? 1 - p : p; // off: outside → in, on: inside → out
            float rr = meR + (R - meR) * travel;
            ring.setStrokeWidth(m.dp(2.5f));
            ring.setColor((m.primary & 0x00FFFFFF) | ((int) (150 * Math.sin(Math.PI * p)) << 24));
            c.drawCircle(cx, cy, rr, ring);
            ring.setStrokeWidth(m.dp(1));
        }

        // this phone: shrinks and greys out when off
        float meScale = 1 - 0.12f * off;
        float r0 = meR * meScale;
        fill.setColor(blend(m.primaryContainer, m.surfaceHigh, off));
        c.drawCircle(cx, cy, r0, fill);
        int iconTint = blend(m.onPrimaryContainer, m.onSurfaceVariant, off);
        drawIcon(c, phone, cx, cy, (int) (m.dp(30) * meScale), iconTint);
        // slash across the icon, drawn progressively
        float s = Math.max(0f, Math.min(1f, (off - 0.35f) / 0.65f));
        if (s > 0) {
            float d = r0 * 0.52f;
            float x0 = cx - d, y0 = cy - d, x1 = x0 + 2 * d * s, y1 = y0 + 2 * d * s;
            arc.setStrokeWidth(m.dp(6));
            arc.setColor(blend(m.primaryContainer, m.surfaceHigh, off));
            c.drawLine(x0, y0, x1, y1, arc);
            arc.setStrokeWidth(m.dp(2.5f));
            arc.setColor(iconTint);
            c.drawLine(x0, y0, x1, y1, arc);
            arc.setStrokeWidth(m.dp(3.5f));
        }
        label.setColor(m.onSurfaceVariant);
        c.drawText(centerLabel, cx, cy + meR + m.dp(18), label);
        if (off > 0) {
            status.setColor((m.onSurfaceVariant & 0x00FFFFFF) | ((int) (255 * off) << 24));
            c.drawText(getContext().getString(dev.local.sharebridge.R.string.mode_off), cx, cy + meR + m.dp(35), status);
        }

        // nearby devices
        hit.clear();
        int n = devices.size();
        boolean twoRings = n > 6;
        float bubble = m.dp(30);
        boolean animating = (scanning && off < 1f) || offAnimating;
        for (int i = 0; i < n; i++) {
            NearbyDevices.Device d = devices.get(i);
            float ringR = twoRings ? (i % 2 == 0 ? R * 0.68f : R * 0.98f) : R * 0.72f;
            double angle = Math.toRadians(-60 + i * (360.0 / Math.max(n, 1)));
            float x = cx + (float) Math.cos(angle) * ringR;
            float y = cy + (float) Math.sin(angle) * ringR;

            float appear = Math.min(1f, (now - d.appearedAt) / 280f);
            if (appear < 1f) animating = true;
            float scale = 0.6f + 0.4f * (float) (1 - Math.pow(1 - appear, 3));
            float br = bubble * scale;

            boolean active = d.state != NearbyDevices.IDLE;
            fill.setColor(active ? m.primaryContainer : m.surfaceHigh);
            fill.setAlpha((int) (255 * appear));
            c.drawCircle(x, y, br, fill);
            fill.setAlpha(255);
            if (d.state == NearbyDevices.DONE) {
                drawIcon(c, check, x, y, (int) (m.dp(26) * scale), m.primary);
            } else {
                drawIcon(c, iconFor(d.type), x, y, (int) (m.dp(26) * scale), active ? m.onPrimaryContainer : m.onSurface);
            }

            if (d.state == NearbyDevices.CONNECTING || d.state == NearbyDevices.WAITING
                    || (d.state == NearbyDevices.SENDING && d.progress < 0)) {
                // indeterminate: rotating arc
                float start = (now % 1100) / 1100f * 360f;
                arc.setColor(m.primary);
                RectF oval = new RectF(x - br - m.dp(5), y - br - m.dp(5), x + br + m.dp(5), y + br + m.dp(5));
                c.drawArc(oval, start, 90, false, arc);
                animating = true;
            } else if (d.state == NearbyDevices.SENDING) {
                arc.setColor((m.primary & 0x00FFFFFF) | 0x33000000);
                RectF oval = new RectF(x - br - m.dp(5), y - br - m.dp(5), x + br + m.dp(5), y + br + m.dp(5));
                c.drawArc(oval, 0, 360, false, arc);
                arc.setColor(m.primary);
                c.drawArc(oval, -90, 360 * Math.max(0.02f, d.progress), false, arc);
            }

            label.setColor(m.onSurface);
            label.setAlpha((int) (255 * appear));
            String name = TextUtils.ellipsize(d.name, label, m.dp(104), TextUtils.TruncateAt.END).toString();
            c.drawText(name, x, y + br + m.dp(20), label);
            label.setAlpha(255);
            if (d.status != null) {
                status.setColor(d.state == NearbyDevices.FAILED ? 0xFFE5484D : m.primary);
                c.drawText(d.status, x, y + br + m.dp(37), status);
            } else if (!d.onLan() && d.reachableOverBluetooth()) {
                status.setColor(m.onSurfaceVariant);
                c.drawText(getContext().getString(dev.local.sharebridge.R.string.via_bluetooth), x, y + br + m.dp(37), status);
            } else if (d.pleShere) {
                status.setColor(m.primary);
                c.drawText("PleShere", x, y + br + m.dp(37), status);
            }
            if (d.pleShere) {
                // small badge on the bubble's lower-right edge
                float bx = x + br * 0.72f, by = y + br * 0.72f;
                fill.setColor(m.bg);
                c.drawCircle(bx, by, m.dp(10), fill);
                fill.setColor(m.primary);
                c.drawCircle(bx, by, m.dp(8), fill);
                status.setColor(m.onPrimary);
                float th = status.getTextSize();
                c.drawText("P", bx, by + th * 0.36f, status);
            }
            hit.add(new float[] {x, y, br + m.dp(16)});
        }

        if (animating) postInvalidateOnAnimation();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_DOWN) return true;
        if (e.getAction() == MotionEvent.ACTION_UP) {
            for (int i = 0; i < hit.size() && i < devices.size(); i++) {
                float[] hh = hit.get(i);
                float dx = e.getX() - hh[0], dy = e.getY() - hh[1];
                if (dx * dx + dy * dy <= hh[2] * hh[2]) {
                    if (click != null) {
                        playSoundEffect(android.view.SoundEffectConstants.CLICK);
                        click.onClick(devices.get(i));
                    }
                    return true;
                }
            }
        }
        return super.onTouchEvent(e);
    }
}
