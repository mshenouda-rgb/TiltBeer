package com.maged.tiltbeer;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.view.MotionEvent;
import android.view.View;

import java.util.Random;

/**
 * A glass beer mug sits on a bar counter. The mug and the bar are static images, rendered once.
 * The beer inside the mug stays level with real gravity, bubbles rise and the head settles.
 * Tip the phone toward your mouth (or sideways past the rim) to drink. Tap or shake to pour another.
 */
public class BeerView extends View {

    // ---- tuning ----
    private static final float FULL = 0.84f;          // beer level when full (fraction of inside height)
    private static final float POUR_RATE = 0.40f;     // level per second while pouring
    private static final float OUTFLOW = 4.0f;        // how fast beer above the lip pours out
    private static final float MAX_FLOW = 1.2f;       // fraction of the mug per second, at most
    private static final int BUBBLES = 55;

    private final Random rnd = new Random();
    private final float dp;

    private int W, H;

    // static artwork
    private Bitmap background, glass;

    // mug geometry
    private float ix0, iy0, ix1, iy1;   // inside of the mug (where beer can be)
    private float innerRadius;
    private final Path innerClip = new Path();

    // filtered accelerometer (device coords; points "up" when still)
    private float ax = 0f, ay = 9.8f, az = 0f;
    private boolean haveAccel = false;

    // surface orientation, u = (sin a, -cos a) is "up" in canvas coords
    private float angle = 0f, angleVel = 0f, sensorAngle = 0f;
    private float spillAmt = 0f;        // 0..1 strength of the stream leaving the mug
    private float lipX, lipSide = -1f;  // the rim corner the beer is pouring over (-1 left, +1 right)
    private float ux = 0f, uy = -1f;
    private float ripple = 0f, time = 0f;

    // state
    private float level = 0f;          // 0..1 of inside height (area-equivalent)
    private float foam = 0f;           // 0..1
    private boolean pouring = true;
    private boolean hasDrunk = false;
    private boolean counted = false;
    private float drinkRate = 0f;
    private int beers;
    private float hintAlpha = 1f;

    private long lastShakeHit = 0;
    private int shakeHits = 0;

    private final float[] bx = new float[BUBBLES], by = new float[BUBBLES];
    private final float[] br = new float[BUBBLES], bs = new float[BUBBLES], bp = new float[BUBBLES];
    private boolean bubblesInit = false;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint beerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint foamPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint foamCellPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bubblePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint streamPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();

    private long lastFrame = 0;
    private boolean running = false;

    private final SharedPreferences prefs;
    private final Sounds sounds = new Sounds();

    public BeerView(Context ctx) {
        super(ctx);
        dp = ctx.getResources().getDisplayMetrics().density;
        prefs = ctx.getSharedPreferences("tiltbeer", Context.MODE_PRIVATE);
        beers = prefs.getInt("beers", 0);

        foamCellPaint.setStyle(Paint.Style.STROKE);
        foamCellPaint.setStrokeWidth(1.1f * dp);
        foamCellPaint.setColor(Color.argb(60, 190, 165, 120));
        bubblePaint.setColor(Color.argb(150, 255, 245, 200));
        streamPaint.setColor(Color.rgb(236, 160, 22));

        textPaint.setColor(Color.WHITE);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(Typeface.DEFAULT_BOLD);
        textPaint.setTextSize(28 * dp);
        textPaint.setShadowLayer(6 * dp, 0, 2 * dp, Color.argb(180, 0, 0, 0));
        subTextPaint.setColor(Color.argb(235, 255, 240, 220));
        subTextPaint.setTextAlign(Paint.Align.CENTER);
        subTextPaint.setTextSize(16 * dp);
        subTextPaint.setShadowLayer(4 * dp, 0, 1 * dp, Color.argb(180, 0, 0, 0));
    }

    // ------------------------------------------------------------------ lifecycle

    public void resume() {
        running = true;
        lastFrame = 0;
        sounds.init();
        if (pouring) sounds.fizz();
        postInvalidateOnAnimation();
    }

    public void pause() {
        running = false;
        sounds.stopAll();
    }

    public void release() {
        sounds.release();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        W = w;
        H = h;
        if (w == 0 || h == 0) return;
        layoutMug();
        background = renderBackground();
        glass = renderGlass();
        bubblesInit = false;
    }

    // mug outline (shared by both renderers)
    private float mx0, my0, mx1, my1, wall, base, counterY;

    private void layoutMug() {
        // big mug: body ~72% of the width (handle uses most of the rest), ~60% of the height
        float bw = Math.min(W * 0.72f, H * 0.42f);
        float bh = Math.min(H * 0.62f, bw * 1.8f);
        float cx = W * 0.04f + bw / 2f;
        mx0 = cx - bw / 2f;
        mx1 = cx + bw / 2f;
        my1 = H * 0.86f;
        my0 = my1 - bh;
        wall = bw * 0.045f;
        base = bh * 0.10f;
        counterY = my1 + 2 * dp;

        ix0 = mx0 + wall;
        ix1 = mx1 - wall;
        iy0 = my0 + wall * 0.6f;
        iy1 = my1 - base;
        innerRadius = bw * 0.07f;
        innerClip.reset();
        innerClip.addRoundRect(new RectF(ix0, iy0, ix1, iy1),
                new float[]{0, 0, 0, 0, innerRadius, innerRadius, innerRadius, innerRadius},
                Path.Direction.CW);
    }

    // ------------------------------------------------------------------ static artwork

    private Bitmap renderBackground() {
        Bitmap b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        // back wall
        p.setShader(new LinearGradient(0, 0, 0, counterY,
                Color.rgb(46, 30, 18), Color.rgb(20, 12, 7), Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, counterY, p);
        // warm light behind the mug
        float gx = (mx0 + mx1) / 2f, gy = (my0 + my1) / 2f;
        p.setShader(new RadialGradient(gx, gy, W * 0.8f,
                Color.argb(110, 255, 170, 70), Color.argb(0, 255, 170, 70), Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, counterY, p);
        // bar counter
        p.setShader(new LinearGradient(0, counterY, 0, H,
                Color.rgb(112, 70, 38), Color.rgb(48, 28, 14), Shader.TileMode.CLAMP));
        c.drawRect(0, counterY, W, H, p);
        p.setShader(null);
        // counter edge highlight
        p.setColor(Color.argb(90, 255, 210, 150));
        c.drawRect(0, counterY, W, counterY + 2 * dp, p);
        // wood grain
        Random r = new Random(11);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.2f * dp);
        for (int i = 0; i < 26; i++) {
            float y = counterY + 6 * dp + r.nextFloat() * (H - counterY);
            p.setColor(Color.argb(20 + r.nextInt(30), 20, 10, 4));
            path.reset();
            path.moveTo(0, y);
            for (float x = 0; x <= W; x += 30 * dp) {
                path.lineTo(x, y + (float) Math.sin(x / (70 * dp) + i) * 3 * dp);
            }
            c.drawPath(path, p);
        }
        p.setStyle(Paint.Style.FILL);
        // shadow under the mug
        float sw = (mx1 - mx0) * 0.75f;
        p.setShader(new RadialGradient(gx, counterY + 6 * dp, sw,
                Color.argb(150, 0, 0, 0), Color.argb(0, 0, 0, 0), Shader.TileMode.CLAMP));
        c.save();
        c.scale(1f, 0.18f, gx, counterY + 6 * dp);
        c.drawCircle(gx, counterY + 6 * dp, sw, p);
        c.restore();
        p.setShader(null);
        return b;
    }

    /** The glass itself, drawn over the beer: tinted glass, thick base, rim, handle and highlights. */
    private Bitmap renderGlass() {
        Bitmap b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        float bw = mx1 - mx0, bh = my1 - my0;
        float outerR = bw * 0.09f;

        // handle (behind-ish, but drawn as thick glass)
        float hx0 = mx1 - wall, hy0 = my0 + bh * 0.16f, hy1 = my1 - bh * 0.22f;
        float hw = bw * 0.30f, ht = bw * 0.11f;
        RectF hr = new RectF(hx0 - hw * 0.2f, hy0, hx0 + hw, hy1);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(ht);
        p.setColor(Color.argb(70, 235, 240, 235));
        c.drawRoundRect(hr, hw * 0.55f, hw * 0.55f, p);
        p.setStrokeWidth(ht * 0.22f);
        p.setColor(Color.argb(150, 255, 255, 255));
        RectF hr2 = new RectF(hr.left + ht * 0.25f, hr.top + ht * 0.25f, hr.right + ht * 0.15f, hr.bottom - ht * 0.25f);
        c.drawRoundRect(hr2, hw * 0.5f, hw * 0.5f, p);
        p.setStyle(Paint.Style.FILL);

        // body tint
        RectF body = new RectF(mx0, my0, mx1, my1);
        Path outer = new Path();
        outer.addRoundRect(body, new float[]{wall, wall, wall, wall, outerR, outerR, outerR, outerR}, Path.Direction.CW);
        p.setColor(Color.argb(26, 220, 235, 230));
        c.drawPath(outer, p);

        // side walls
        p.setShader(new LinearGradient(mx0, 0, mx0 + wall, 0,
                Color.argb(120, 255, 255, 255), Color.argb(40, 220, 235, 230), Shader.TileMode.CLAMP));
        c.drawRect(mx0, my0, mx0 + wall, my1 - outerR, p);
        p.setShader(new LinearGradient(mx1 - wall, 0, mx1, 0,
                Color.argb(40, 220, 235, 230), Color.argb(110, 255, 255, 255), Shader.TileMode.CLAMP));
        c.drawRect(mx1 - wall, my0, mx1, my1 - outerR, p);
        p.setShader(null);

        // thick base
        c.save();
        c.clipPath(outer);
        p.setShader(new LinearGradient(0, iy1, 0, my1,
                Color.argb(110, 235, 245, 240), Color.argb(60, 200, 215, 210), Shader.TileMode.CLAMP));
        c.drawRect(mx0, iy1, mx1, my1, p);
        p.setShader(null);
        p.setColor(Color.argb(140, 255, 255, 255));
        c.drawRect(ix0 + innerRadius, iy1 - 1 * dp, ix1 - innerRadius, iy1 + 1 * dp, p);
        c.restore();

        // panel facets
        p.setColor(Color.argb(22, 255, 255, 255));
        int panels = 6;
        for (int i = 1; i < panels; i++) {
            float x = ix0 + (ix1 - ix0) * i / panels;
            c.drawRect(x - 0.8f * dp, my0 + bh * 0.08f, x + 0.8f * dp, iy1 - bh * 0.02f, p);
        }

        // long highlights
        p.setShader(new LinearGradient(0, my0, 0, my1,
                Color.argb(120, 255, 255, 255), Color.argb(10, 255, 255, 255), Shader.TileMode.CLAMP));
        c.drawRoundRect(new RectF(mx0 + bw * 0.10f, my0 + bh * 0.06f, mx0 + bw * 0.16f, my1 - bh * 0.16f),
                bw * 0.03f, bw * 0.03f, p);
        p.setShader(new LinearGradient(0, my0, 0, my1,
                Color.argb(70, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP));
        c.drawRoundRect(new RectF(mx0 + bw * 0.20f, my0 + bh * 0.06f, mx0 + bw * 0.225f, my1 - bh * 0.30f),
                bw * 0.02f, bw * 0.02f, p);
        c.drawRoundRect(new RectF(mx1 - bw * 0.12f, my0 + bh * 0.10f, mx1 - bw * 0.095f, my1 - bh * 0.20f),
                bw * 0.02f, bw * 0.02f, p);
        p.setShader(null);

        // rim
        p.setColor(Color.argb(170, 255, 255, 255));
        c.drawRoundRect(new RectF(mx0 - 1 * dp, my0 - wall * 0.5f, mx1 + 1 * dp, my0 + wall * 0.6f),
                wall * 0.6f, wall * 0.6f, p);
        p.setColor(Color.argb(60, 255, 255, 255));
        c.drawRect(ix0, my0 + wall * 0.6f, ix1, my0 + wall * 1.1f, p);

        // outline
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.2f * dp);
        p.setColor(Color.argb(90, 255, 255, 255));
        c.drawPath(outer, p);
        p.setStyle(Paint.Style.FILL);
        return b;
    }

    // ------------------------------------------------------------------ input

    public void onAccel(float x, float y, float z) {
        if (!haveAccel) {
            ax = x; ay = y; az = z;
            haveAccel = true;
        }
        float dx = x - ax, dy = y - ay, dz = z - az;
        float jolt = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        long now = System.currentTimeMillis();
        if (jolt > 14f) {
            if (now - lastShakeHit < 700) shakeHits++; else shakeHits = 1;
            lastShakeHit = now;
            if (shakeHits >= 3 && level < FULL * 0.9f) {
                shakeHits = 0;
                startPour();
            }
        }
        final float k = 0.12f;
        ax += (x - ax) * k;
        ay += (y - ay) * k;
        az += (z - az) * k;

        // The surface is always level with the real world: perpendicular to gravity as seen in
        // the plane of the screen. If the phone lies almost flat, keep the last direction.
        float inPlane = (float) Math.sqrt(ax * ax + ay * ay);
        if (inPlane > 1.5f) sensorAngle = (float) Math.atan2(ax, ay);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_DOWN) {
            if (!pouring && level < FULL * 0.98f) startPour();
            return true;
        }
        return super.onTouchEvent(e);
    }

    private void startPour() {
        if (pouring) return;
        pouring = true;
        counted = false;
        sounds.fizz();
    }

    // ------------------------------------------------------------------ simulation

    private void step(float dt) {
        time += dt;
        // gently damped spring so the beer lags the glass a little (slosh), then settles level
        float diff = wrap(sensorAngle - angle);
        angleVel += (diff * 90f - angleVel * 13f) * dt;
        angle = wrap(angle + angleVel * dt);
        ux = (float) Math.sin(angle);
        uy = (float) -Math.cos(angle);
        ripple = ripple * (float) Math.exp(-2.5 * dt) + Math.min(1f, Math.abs(angleVel) * 0.15f) * dt * 6f;
        ripple = Math.min(ripple, 1f);

        // The lower of the two rim corners is the lip the beer can leave over.
        float dl = ix0 * ux + iy0 * uy, dr = ix1 * ux + iy0 * uy;
        lipSide = dl <= dr ? -1f : 1f;
        lipX = lipSide < 0 ? ix0 : ix1;
        float interior = (ix1 - ix0) * (iy1 - iy0);
        float holdable = areaBelow(Math.min(dl, dr)) / interior;   // most the mug can hold at this tilt

        drinkRate = 0f;
        if (pouring) {
            level = Math.min(FULL, level + POUR_RATE * dt);
            foam = Math.min(1f, foam + 0.8f * dt);
            if (level >= FULL) {
                pouring = false;
                hintAlpha = hasDrunk ? 0f : 1f;
            }
        } else if (level > 0f) {
            float excess = level - holdable;
            if (excess > 0f) {
                // only the beer above the lip pours out, faster the more is above it
                float flow = Math.min(MAX_FLOW, OUTFLOW * excess + 0.04f);
                float next = Math.max(Math.max(0f, holdable), level - flow * dt);
                drinkRate = (level - next) / dt;
                level = next;
                hasDrunk = true;
                foam = Math.max(0.15f, foam - drinkRate * 2f * dt);
                if (level < 0.002f) level = 0f;
                if (level <= 0f && !counted) {
                    counted = true;
                    beers++;
                    prefs.edit().putInt("beers", beers).apply();
                }
            } else if (foam > 0.5f) {
                foam -= (foam - 0.5f) * 0.05f * dt;
            }
        }
        float targetSpill = drinkRate > 0.005f ? Math.min(1f, 0.25f + drinkRate / 0.6f) : 0f;
        spillAmt += (targetSpill - spillAmt) * Math.min(1f, dt * (targetSpill > spillAmt ? 14f : 5f));
        if (hasDrunk) hintAlpha = Math.max(0f, hintAlpha - dt * 1.5f);
        sounds.glug(Math.min(1f, drinkRate / 0.5f));
    }

    private static float wrap(float a) {
        while (a > Math.PI) a -= (float) (2 * Math.PI);
        while (a < -Math.PI) a += (float) (2 * Math.PI);
        return a;
    }

    // ------------------------------------------------------------------ geometry

    private float dotC(int i) {
        float x = (i == 1 || i == 2) ? ix1 : ix0;
        float y = (i >= 2) ? iy1 : iy0;
        return x * ux + y * uy;
    }

    /** Area of the inside of the mug lying below the surface line dot(p,u) = d. */
    private float areaBelow(float d) {
        float[] xs = {ix0, ix1, ix1, ix0};
        float[] ys = {iy0, iy0, iy1, iy1};
        float[] ox = new float[8], oy = new float[8];
        int n = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            float di = xs[i] * ux + ys[i] * uy - d;
            float dj = xs[j] * ux + ys[j] * uy - d;
            if (di <= 0) { ox[n] = xs[i]; oy[n] = ys[i]; n++; }
            if ((di <= 0) != (dj <= 0)) {
                float t = di / (di - dj);
                ox[n] = xs[i] + (xs[j] - xs[i]) * t;
                oy[n] = ys[i] + (ys[j] - ys[i]) * t;
                n++;
            }
        }
        float a = 0;
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            a += ox[i] * oy[j] - ox[j] * oy[i];
        }
        return Math.abs(a) * 0.5f;
    }

    private float levelOffset(float fraction) {
        float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
        for (int i = 0; i < 4; i++) { float v = dotC(i); lo = Math.min(lo, v); hi = Math.max(hi, v); }
        float target = fraction * (ix1 - ix0) * (iy1 - iy0);
        for (int i = 0; i < 26; i++) {
            float mid = (lo + hi) * 0.5f;
            if (areaBelow(mid) < target) lo = mid; else hi = mid;
        }
        return (lo + hi) * 0.5f;
    }

    // ------------------------------------------------------------------ drawing

    @Override
    protected void onDraw(Canvas canvas) {
        long now = System.nanoTime();
        float dt = lastFrame == 0 ? 0.016f : Math.min(0.05f, (now - lastFrame) / 1e9f);
        lastFrame = now;
        if (background == null) { if (running) postInvalidateOnAnimation(); return; }

        step(dt);

        canvas.drawBitmap(background, 0, 0, bitmapPaint);

        float cx = (ix0 + ix1) / 2f;
        if (pouring) {
            float sw = 12f * dp + (float) Math.sin(time * 40) * 1.5f * dp;
            p.setShader(new LinearGradient(cx - sw / 2, 0, cx + sw / 2, 0,
                    Color.rgb(200, 120, 10), Color.rgb(250, 195, 60), Shader.TileMode.MIRROR));
            canvas.drawRect(cx - sw / 2f, 0, cx + sw / 2f, iy1, p);
            p.setShader(null);
        }

        if (level > 0.0005f) {
            float d = levelOffset(level);
            float tx = -uy, ty = ux;
            // closest point on the surface line to the mug's centre line
            float mcx = cx, mcy = (iy0 + iy1) / 2f;
            float off = mcx * ux + mcy * uy - d;
            float sx = mcx - ux * off, sy = mcy - uy * off;
            float span = (ix1 - ix0) + (iy1 - iy0);

            canvas.save();
            canvas.clipPath(innerClip);

            // beer body with a wavy surface
            float deep = iy1;
            float hh = (iy1 - iy0) * 0.9f;
            beerPaint.setShader(new LinearGradient(sx, sy, sx - ux * hh, sy - uy * hh,
                    new int[]{Color.rgb(252, 196, 52), Color.rgb(230, 146, 16), Color.rgb(176, 92, 6)},
                    new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
            path.reset();
            float amp = ripple * 5f * dp;
            float stepS = 8f * dp;
            boolean first = true;
            for (float s = -span; s <= span; s += stepS) {
                float wv = (float) Math.sin(s / (22 * dp) - time * 7f) * amp;
                float x = sx + tx * s + ux * wv, y = sy + ty * s + uy * wv;
                if (first) { path.moveTo(x, y); first = false; } else path.lineTo(x, y);
            }
            path.lineTo(sx + tx * span - ux * 3 * span, sy + ty * span - uy * 3 * span);
            path.lineTo(sx - tx * span - ux * 3 * span, sy - ty * span - uy * 3 * span);
            path.close();
            canvas.drawPath(path, beerPaint);

            drawBubbles(canvas, d, dt);
            drawFoam(canvas, sx, sy, tx, ty, span, amp);

            canvas.restore();
        }

        canvas.drawBitmap(glass, 0, 0, bitmapPaint);
        drawSpill(canvas);
        drawText(canvas);

        if (running) postInvalidateOnAnimation();
    }

    /** Beer leaving over the lip and falling under real gravity (toward whichever way is down). */
    private void drawSpill(Canvas canvas) {
        if (spillAmt < 0.02f) return;
        float tx = -uy, ty = ux;
        // tangent pointing away from the mug at the lip
        if (tx * lipSide < 0) { tx = -tx; ty = -ty; }
        float sx0 = lipX + lipSide * wall * 0.6f, sy0 = my0 - wall * 0.1f;
        float v0 = (50f + 230f * spillAmt) * dp;     // speed leaving the lip
        float g = 2200f * dp;                        // gravity, pixels/s^2, along -u
        float gx = -ux * g, gy = -uy * g;
        float baseW = (3f + 13f * spillAmt) * dp;

        int n = 40;
        float[] px = new float[n], py = new float[n], nx = new float[n], ny = new float[n], hw = new float[n];
        float sMax = 1.4f;
        int count = 0;
        for (int i = 0; i < n; i++) {
            float t = sMax * i / (n - 1);
            float vx = tx * v0 + gx * t, vy = ty * v0 + gy * t;
            px[i] = sx0 + tx * v0 * t + 0.5f * gx * t * t;
            py[i] = sy0 + ty * v0 * t + 0.5f * gy * t * t;
            float m = (float) Math.sqrt(vx * vx + vy * vy);
            nx[i] = -vy / m;
            ny[i] = vx / m;
            // the stream thins as it speeds up (same flow, faster = narrower)
            float thin = (float) Math.sqrt(v0 / Math.max(v0, m));
            float wob = 1f + (float) Math.sin(t * 25f - time * 22f) * 0.10f;
            hw[i] = baseW * Math.max(0.35f, thin) * wob;
            count = i + 1;
            if (px[i] < -60 * dp || px[i] > W + 60 * dp || py[i] < -60 * dp || py[i] > H + 60 * dp) break;
        }
        if (count < 2) return;
        path.reset();
        for (int i = 0; i < count; i++) {
            float x = px[i] + nx[i] * hw[i], y = py[i] + ny[i] * hw[i];
            if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
        }
        for (int i = count - 1; i >= 0; i--) path.lineTo(px[i] - nx[i] * hw[i], py[i] - ny[i] * hw[i]);
        path.close();
        int a = (int) (255 * Math.min(1f, spillAmt * 2.5f));
        p.setShader(new LinearGradient(px[0], py[0], px[count - 1], py[count - 1],
                new int[]{Color.argb(a, 250, 200, 70), Color.argb(a, 234, 152, 20), Color.argb(a, 214, 128, 10)},
                new float[]{0f, 0.35f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawPath(path, p);
        p.setShader(null);

        // glossy highlight
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(Math.max(1f, baseW * 0.25f));
        p.setColor(Color.argb((int) (100 * spillAmt), 255, 245, 210));
        path.reset();
        for (int i = 1; i < count - 1; i++) {
            float x = px[i] + nx[i] * hw[i] * 0.35f, y = py[i] + ny[i] * hw[i] * 0.35f;
            if (i == 1) path.moveTo(x, y); else path.lineTo(x, y);
        }
        canvas.drawPath(path, p);
        p.setStyle(Paint.Style.FILL);

        // droplets riding the stream
        Random r = new Random(9);
        float sEnd = sMax * (count - 1) / (n - 1);
        for (int i = 0; i < 14; i++) {
            float t = ((time * 0.9f + i / 14f) % 1f) * sEnd;
            float x = sx0 + tx * v0 * t + 0.5f * gx * t * t;
            float y = sy0 + ty * v0 * t + 0.5f * gy * t * t;
            int k = Math.min(count - 1, (int) (t / sMax * (n - 1)));
            float off = (r.nextFloat() - 0.5f) * hw[k] * 3.2f;
            float rad = (1.2f + r.nextFloat() * 2.5f) * dp * (0.4f + 0.6f * spillAmt);
            p.setColor(i % 4 == 0 ? Color.argb(200, 255, 248, 230) : Color.argb(220, 238, 160, 25));
            canvas.drawCircle(x + nx[k] * off, y + ny[k] * off, rad, p);
        }
        // a little foam curling over the lip
        p.setColor(Color.argb((int) (210 * spillAmt), 255, 248, 232));
        canvas.drawCircle(sx0 - lipSide * wall * 0.3f, sy0, baseW * 0.9f + 2 * dp, p);
    }

    private void drawFoam(Canvas canvas, float sx, float sy, float tx, float ty, float span, float amp) {
        float h = iy1 - iy0;
        float thick = (h * 0.11f * foam + 3f * dp) * Math.min(1f, level * 8f);
        if (thick < 1f) return;
        foamPaint.setShader(new LinearGradient(sx, sy, sx + ux * thick, sy + uy * thick,
                Color.rgb(236, 214, 165), Color.rgb(255, 251, 240), Shader.TileMode.CLAMP));
        path.reset();
        float stepS = 7f * dp;
        boolean first = true;
        for (float s = -span; s <= span; s += stepS) {
            float wv = (float) Math.sin(s / (22 * dp) - time * 7f) * amp;
            float bump = (float) (Math.sin(s / (9 * dp) + time * 0.7) * 0.5
                    + Math.sin(s / (23 * dp) - time * 0.4) * 0.5) * thick * 0.12f;
            float hh = thick + wv + bump;
            float x = sx + tx * s + ux * hh, y = sy + ty * s + uy * hh;
            if (first) { path.moveTo(x, y); first = false; } else path.lineTo(x, y);
        }
        float back = 2f * dp;
        path.lineTo(sx + tx * span - ux * back, sy + ty * span - uy * back);
        path.lineTo(sx - tx * span - ux * back, sy - ty * span - uy * back);
        path.close();
        canvas.drawPath(path, foamPaint);

        Random r = new Random(5);
        int cells = (int) ((ix1 - ix0) / (9 * dp));
        for (int i = 0; i < cells; i++) {
            float s = (r.nextFloat() - 0.5f) * (ix1 - ix0) * 1.2f;
            float hh = r.nextFloat() * thick * 0.8f;
            float rad = (1.2f + r.nextFloat() * 2.8f) * dp;
            canvas.drawCircle(sx + tx * s + ux * hh, sy + ty * s + uy * hh, rad, foamCellPaint);
        }
    }

    private void respawnBubble(int i, float d, boolean anywhere) {
        float bxv = ix0 + rnd.nextFloat() * (ix1 - ix0), byv = iy1 - rnd.nextFloat() * 8 * dp, best = Float.MAX_VALUE;
        for (int k = 0; k < 5; k++) {
            float x = ix0 + innerRadius * 0.5f + rnd.nextFloat() * (ix1 - ix0 - innerRadius);
            float y = iy0 + rnd.nextFloat() * (iy1 - iy0);
            float dot = x * ux + y * uy;
            if (dot < d - 6 * dp && dot < best) { best = dot; bxv = x; byv = y; }
        }
        bx[i] = bxv;
        by[i] = byv;
        br[i] = (0.7f + rnd.nextFloat() * 1.8f) * dp;
        bs[i] = (30f + rnd.nextFloat() * 70f) * dp;
        bp[i] = rnd.nextFloat() * 6.28f;
    }

    private void drawBubbles(Canvas canvas, float d, float dt) {
        if (!bubblesInit && level > 0.2f) {
            for (int i = 0; i < BUBBLES; i++) respawnBubble(i, d, true);
            bubblesInit = true;
        }
        if (level < 0.03f) return;
        int active = pouring ? BUBBLES : (int) (BUBBLES * (0.4f + 0.6f * level / FULL));
        for (int i = 0; i < active; i++) {
            bp[i] += dt * 4f;
            // bubbles rise straight up in the real world
            by[i] += uy * bs[i] * dt;
            bx[i] += ux * bs[i] * dt + (float) Math.sin(bp[i]) * 4f * dp * dt;
            if (bx[i] * ux + by[i] * uy > d - br[i] || by[i] < iy0 || by[i] > iy1 || bx[i] < ix0 || bx[i] > ix1) {
                respawnBubble(i, d, false);
                continue;
            }
            if (bx[i] * ux + by[i] * uy < d) canvas.drawCircle(bx[i], by[i], br[i], bubblePaint);
        }
    }

    private void drawText(Canvas canvas) {
        float cx = W / 2f;
        float ty = Math.max(48 * dp, my0 * 0.45f);
        if (!pouring && level <= 0f) {
            canvas.drawText("Cheers! 🍻", cx, ty, textPaint);
            canvas.drawText("Tap or shake to pour another", cx, ty + 30 * dp, subTextPaint);
            canvas.drawText("Beers finished: " + beers, cx, H - 40 * dp, subTextPaint);
        } else if (!pouring && hintAlpha > 0.01f) {
            int a = (int) (255 * hintAlpha);
            textPaint.setAlpha(a);
            subTextPaint.setAlpha(a);
            canvas.drawText("Tilt to drink 🍺", cx, ty, textPaint);
            canvas.drawText("Tip it like a real mug", cx, ty + 30 * dp, subTextPaint);
            textPaint.setAlpha(255);
            subTextPaint.setAlpha(235);
        }
    }

    // ------------------------------------------------------------------ sound

    /** Procedurally generated glug loop and pour fizz, so the app ships with no audio files. */
    private class Sounds {
        private static final int RATE = 22050;
        private AudioTrack glugTrack, fizzTrack;
        private boolean glugPlaying = false;
        private short[] glugData, fizzData;

        void init() {
            if (glugTrack != null) return;
            try {
                if (glugData == null) glugData = makeGlugs();
                if (fizzData == null) fizzData = makeFizz();
                glugTrack = makeTrack(glugData);
                glugTrack.setLoopPoints(0, glugData.length, -1);
                fizzTrack = makeTrack(fizzData);
            } catch (Exception e) {
                glugTrack = null;
                fizzTrack = null;
            }
        }

        private AudioTrack makeTrack(short[] data) {
            AudioTrack t = new AudioTrack(AudioManager.STREAM_MUSIC, RATE,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    data.length * 2, AudioTrack.MODE_STATIC);
            t.write(data, 0, data.length);
            return t;
        }

        void glug(float intensity) {
            if (glugTrack == null) return;
            try {
                if (intensity > 0.02f) {
                    glugTrack.setVolume(Math.min(1f, 0.35f + intensity));
                    if (!glugPlaying) { glugTrack.play(); glugPlaying = true; }
                } else if (glugPlaying) {
                    glugTrack.pause();
                    glugPlaying = false;
                }
            } catch (Exception ignored) { }
        }

        void fizz() {
            if (fizzTrack == null) return;
            try {
                fizzTrack.stop();
                fizzTrack.reloadStaticData();
                fizzTrack.play();
            } catch (Exception ignored) { }
        }

        void stopAll() {
            try {
                if (glugTrack != null && glugPlaying) { glugTrack.pause(); glugPlaying = false; }
                if (fizzTrack != null) fizzTrack.stop();
            } catch (Exception ignored) { }
        }

        void release() {
            if (glugTrack != null) glugTrack.release();
            if (fizzTrack != null) fizzTrack.release();
            glugTrack = null;
            fizzTrack = null;
        }

        private short[] makeGlugs() {
            int n = (int) (RATE * 1.2f);
            float[] buf = new float[n];
            Random r = new Random(42);
            float t0 = 0.02f;
            while (t0 < 1.1f) {
                float dur = 0.07f + r.nextFloat() * 0.05f;
                float f0 = 380f + r.nextFloat() * 160f, f1 = 120f + r.nextFloat() * 60f;
                int start = (int) (t0 * RATE), len = (int) (dur * RATE);
                double phase = 0;
                for (int i = 0; i < len && start + i < n; i++) {
                    float pp = (float) i / len;
                    float f = f0 + (f1 - f0) * pp;
                    phase += 2 * Math.PI * f / RATE;
                    float env = (float) (Math.min(1.0, i / (0.004 * RATE)) * Math.exp(-pp * 4));
                    buf[start + i] += (float) Math.sin(phase) * env * 0.8f;
                }
                t0 += 0.13f + r.nextFloat() * 0.12f;
            }
            return toPcm(buf);
        }

        private short[] makeFizz() {
            int n = (int) (RATE * 2.4f);
            float[] buf = new float[n];
            Random r = new Random(3);
            float prev = 0;
            for (int i = 0; i < n; i++) {
                float t = (float) i / n;
                float white = r.nextFloat() * 2 - 1;
                float hp = white - prev;
                prev = white;
                float env = Math.min(1f, t * 12f) * (1f - t) * (1f - t);
                float pop = r.nextFloat() < 0.002f ? (r.nextFloat() * 2 - 1) * 1.5f : 0f;
                buf[i] = (hp * 0.25f + pop) * env;
            }
            return toPcm(buf);
        }

        private short[] toPcm(float[] buf) {
            short[] out = new short[buf.length];
            for (int i = 0; i < buf.length; i++) {
                float v = Math.max(-1f, Math.min(1f, buf[i]));
                out[i] = (short) (v * 26000);
            }
            return out;
        }
    }
}
