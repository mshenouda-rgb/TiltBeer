package com.maged.tiltbeer;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.view.MotionEvent;
import android.view.View;

import java.util.Random;

/**
 * The whole screen is a pint of beer. The liquid surface stays level with real gravity
 * (with a little slosh), bubbles rise, and tipping the top of the phone toward your mouth
 * drains it. Tap or shake to pour a fresh one.
 */
public class BeerView extends View {

    // ---- tuning ----
    private static final float POUR_RATE = 0.45f;          // fill per second while refilling
    private static final float DRINK_GAIN = 0.008f;        // fill per second per degree past threshold
    private static final float DRINK_MAX = 0.40f;          // max fill per second
    private static final int BUBBLES = 48;

    private final Random rnd = new Random();
    private final float dp;

    // screen
    private int W, H;

    // filtered accelerometer (device coords, points "up" when still)
    private float ax = 0f, ay = 9.8f, az = 0f;
    private boolean haveAccel = false;

    // liquid surface orientation: up vector u = (sin a, -cos a) in canvas coords
    private float angle = 0f, angleVel = 0f, targetAngle = 0f;
    private float ux = 0f, uy = -1f;

    // state
    private float fill = 0f;       // 0..1 of screen area
    private float foam = 0f;       // 0..1 head size
    private boolean refilling = true;
    private boolean hasDrunk = false;
    private boolean countedThisGlass = false;
    private float drinkRate = 0f;
    private int beers;
    private float hintAlpha = 1f;
    private float foamPhase = 0f;

    // shake detection
    private long lastShakeHit = 0;
    private int shakeHits = 0;

    // bubbles
    private final float[] bx = new float[BUBBLES], by = new float[BUBBLES];
    private final float[] br = new float[BUBBLES], bs = new float[BUBBLES], bp = new float[BUBBLES];
    private boolean bubblesInit = false;

    // drawing
    private final Paint beerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint foamPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint foamDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bubblePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint();
    private final Paint glassPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint streamPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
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

        foamPaint.setColor(Color.rgb(255, 248, 231));
        foamDotPaint.setColor(Color.argb(70, 210, 190, 150));
        foamDotPaint.setStyle(Paint.Style.STROKE);
        foamDotPaint.setStrokeWidth(1.2f * dp);
        bubblePaint.setColor(Color.argb(110, 255, 255, 240));
        glassPaint.setColor(Color.argb(28, 255, 255, 255));
        streamPaint.setColor(Color.rgb(240, 170, 20));

        textPaint.setColor(Color.WHITE);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(Typeface.DEFAULT_BOLD);
        textPaint.setTextSize(30 * dp);
        textPaint.setShadowLayer(6 * dp, 0, 2 * dp, Color.argb(160, 0, 0, 0));
        subTextPaint.setColor(Color.argb(230, 255, 255, 255));
        subTextPaint.setTextAlign(Paint.Align.CENTER);
        subTextPaint.setTextSize(17 * dp);
        subTextPaint.setShadowLayer(4 * dp, 0, 1 * dp, Color.argb(160, 0, 0, 0));

        setKeepScreenOn(true);
    }

    // ------------------------------------------------------------------ lifecycle

    public void resume() {
        running = true;
        lastFrame = 0;
        sounds.init();
        if (refilling) sounds.fizz();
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
        bgPaint.setShader(new LinearGradient(0, 0, 0, h,
                Color.rgb(48, 44, 40), Color.rgb(14, 13, 12), Shader.TileMode.CLAMP));
        bubblesInit = false;
    }

    // ------------------------------------------------------------------ input

    public void onAccel(float x, float y, float z) {
        if (!haveAccel) {
            ax = x; ay = y; az = z;
            haveAccel = true;
        }
        // shake = big difference between raw and smoothed reading
        float dx = x - ax, dy = y - ay, dz = z - az;
        float jolt = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        long now = System.currentTimeMillis();
        if (jolt > 14f) {
            if (now - lastShakeHit < 700) shakeHits++; else shakeHits = 1;
            lastShakeHit = now;
            if (shakeHits >= 3 && fill < 0.9f) {
                shakeHits = 0;
                startRefill();
            }
        }
        final float k = 0.15f; // low-pass
        ax += (x - ax) * k;
        ay += (y - ay) * k;
        az += (z - az) * k;

        // in-screen-plane "up" direction (canvas y points down)
        float px = ax, py = -ay;
        float m = (float) Math.sqrt(px * px + py * py);
        if (m > 1.0f) {
            targetAngle = (float) Math.atan2(px / m, -py / m);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_DOWN) {
            if (!refilling && fill < 0.98f) startRefill();
            return true;
        }
        return super.onTouchEvent(e);
    }

    private void startRefill() {
        if (refilling) return;
        refilling = true;
        countedThisGlass = false;
        sounds.fizz();
    }

    // ------------------------------------------------------------------ simulation

    private void step(float dt) {
        // slosh: under-damped spring on the surface angle
        float diff = wrap(targetAngle - angle);
        angleVel += (diff * 140f - angleVel * 9f) * dt;
        angle = wrap(angle + angleVel * dt);
        ux = (float) Math.sin(angle);
        uy = (float) -Math.cos(angle);
        foamPhase += dt * (1.2f + Math.abs(angleVel) * 0.5f);

        drinkRate = 0f;
        if (refilling) {
            fill = Math.min(1f, fill + POUR_RATE * dt);
            foam = Math.min(1f, foam + 0.9f * dt);
            if (fill >= 1f) {
                refilling = false;
                hintAlpha = hasDrunk ? 0f : 1f;
            }
        } else if (fill > 0f && haveAccel) {
            // angle between the phone's top edge and straight up, in degrees
            float mag = (float) Math.sqrt(ax * ax + ay * ay + az * az);
            if (mag > 1f) {
                float c = Math.max(-1f, Math.min(1f, ay / mag));
                float tilt = (float) Math.toDegrees(Math.acos(c));
                // a full glass spills sooner than a nearly empty one
                float threshold = 60f + (1f - fill) * 60f;
                if (tilt > threshold) {
                    drinkRate = Math.min(DRINK_MAX, (tilt - threshold) * DRINK_GAIN);
                }
            }
            if (drinkRate > 0f) {
                hasDrunk = true;
                fill = Math.max(0f, fill - drinkRate * dt);
                foam = Math.max(0.12f, foam - drinkRate * 1.3f * dt);
                if (fill <= 0f && !countedThisGlass) {
                    countedThisGlass = true;
                    beers++;
                    prefs.edit().putInt("beers", beers).apply();
                }
            } else if (foam > 0.45f) {
                foam -= (foam - 0.45f) * 0.04f * dt; // head slowly settles
            }
        }
        if (hasDrunk) hintAlpha = Math.max(0f, hintAlpha - dt * 1.5f);
        sounds.glug(drinkRate / DRINK_MAX);
    }

    private static float wrap(float a) {
        while (a > Math.PI) a -= 2 * Math.PI;
        while (a < -Math.PI) a += 2 * Math.PI;
        return a;
    }

    // ------------------------------------------------------------------ geometry

    /** Area of the screen rectangle on the "below" side of the line dot(p,u) = d. */
    private float areaBelow(float d) {
        float[] xs = {0, W, W, 0};
        float[] ys = {0, 0, H, H};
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

    private float minDot() {
        return Math.min(0f, W * ux) + Math.min(0f, H * uy);
    }

    private float maxDot() {
        return Math.max(0f, W * ux) + Math.max(0f, H * uy);
    }

    /** Surface offset d so the liquid covers `fraction` of the screen. */
    private float levelFor(float fraction) {
        float lo = minDot(), hi = maxDot();
        float target = fraction * W * H;
        for (int i = 0; i < 28; i++) {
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
        if (W == 0 || H == 0) { if (running) postInvalidateOnAnimation(); return; }

        step(dt);

        canvas.drawRect(0, 0, W, H, bgPaint);

        float tx = -uy, ty = ux;               // surface tangent
        float d = levelFor(fill);
        float sx = ux * d, sy = uy * d;        // a point on the surface
        float L = 3f * (W + H);

        // pouring stream
        if (refilling) {
            float sw = 16f * dp + (float) Math.sin(foamPhase * 9) * 2f * dp;
            canvas.drawRect(W / 2f - sw / 2f, 0, W / 2f + sw / 2f, H, streamPaint);
        }

        if (fill > 0.0005f) {
            // beer body, gradient deeper toward the bottom of the liquid
            float topX = sx, topY = sy;
            float botX = ux * minDot(), botY = uy * minDot();
            beerPaint.setShader(new LinearGradient(topX, topY, botX, botY,
                    new int[]{Color.rgb(250, 190, 40), Color.rgb(226, 140, 10), Color.rgb(170, 88, 4)},
                    new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
            path.reset();
            path.moveTo(sx + tx * L, sy + ty * L);
            path.lineTo(sx - tx * L, sy - ty * L);
            path.lineTo(sx - tx * L - ux * L, sy - ty * L - uy * L);
            path.lineTo(sx + tx * L - ux * L, sy + ty * L - uy * L);
            path.close();
            canvas.drawPath(path, beerPaint);

            drawBubbles(canvas, d, dt);
            drawFoam(canvas, sx, sy, tx, ty);
        }

        // glass highlights
        canvas.drawRect(W * 0.07f, 0, W * 0.11f, H, glassPaint);
        canvas.drawRect(W * 0.14f, 0, W * 0.155f, H, glassPaint);
        canvas.drawRect(W * 0.90f, 0, W * 0.915f, H, glassPaint);

        drawText(canvas);

        if (running) postInvalidateOnAnimation();
    }

    private void drawFoam(Canvas canvas, float sx, float sy, float tx, float ty) {
        float thick = (H * 0.10f * foam + 5f * dp) * Math.min(1f, fill * 10f);
        if (thick < 1f) return;
        // visible span along the tangent
        float[] cx = {0, W, W, 0}, cy = {0, 0, H, H};
        float tmin = Float.MAX_VALUE, tmax = -Float.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            float s = (cx[i] - sx) * tx + (cy[i] - sy) * ty;
            tmin = Math.min(tmin, s);
            tmax = Math.max(tmax, s);
        }
        tmin -= 20 * dp;
        tmax += 20 * dp;
        float step = 10f * dp;
        float amp = thick * 0.18f + 2f * dp;

        foamPaint.setShader(new LinearGradient(sx, sy, sx + ux * thick, sy + uy * thick,
                Color.rgb(238, 220, 175), Color.rgb(255, 250, 238), Shader.TileMode.CLAMP));
        path.reset();
        boolean first = true;
        for (float s = tmin; s <= tmax; s += step) {
            float bump = (float) (Math.sin(s / (18 * dp) + foamPhase) * 0.55
                    + Math.sin(s / (7 * dp) - foamPhase * 1.7) * 0.3
                    + Math.sin(s / (41 * dp) + foamPhase * 0.4) * 0.4);
            float h = thick + bump * amp;
            float x = sx + tx * s + ux * h;
            float y = sy + ty * s + uy * h;
            if (first) { path.moveTo(x, y); first = false; } else path.lineTo(x, y);
        }
        float back = 2f * dp; // overlap slightly into the beer
        path.lineTo(sx + tx * tmax - ux * back, sy + ty * tmax - uy * back);
        path.lineTo(sx + tx * tmin - ux * back, sy + ty * tmin - uy * back);
        path.close();
        canvas.drawPath(path, foamPaint);

        // a few foam cells
        Random r = new Random(7);
        int cells = (int) ((tmax - tmin) / (14 * dp));
        for (int i = 0; i < cells; i++) {
            float s = tmin + r.nextFloat() * (tmax - tmin);
            float h = r.nextFloat() * thick * 0.8f;
            float rad = (1.5f + r.nextFloat() * 3.5f) * dp;
            canvas.drawCircle(sx + tx * s + ux * h, sy + ty * s + uy * h, rad, foamDotPaint);
        }
    }

    private void respawnBubble(int i, float d) {
        float best = Float.MAX_VALUE, bxv = W / 2f, byv = H;
        for (int k = 0; k < 4; k++) {
            float x = rnd.nextFloat() * W, y = rnd.nextFloat() * H;
            float dot = x * ux + y * uy;
            if (dot < d - 10 * dp && dot < best) { best = dot; bxv = x; byv = y; }
        }
        bx[i] = bxv;
        by[i] = byv;
        br[i] = (0.8f + rnd.nextFloat() * 2.4f) * dp;
        bs[i] = (40f + rnd.nextFloat() * 120f) * dp;
        bp[i] = rnd.nextFloat() * 6.28f;
    }

    private void drawBubbles(Canvas canvas, float d, float dt) {
        if (!bubblesInit) {
            for (int i = 0; i < BUBBLES; i++) {
                respawnBubble(i, d);
                // scatter initial heights
                float x = rnd.nextFloat() * W, y = rnd.nextFloat() * H;
                if (x * ux + y * uy < d) { bx[i] = x; by[i] = y; }
            }
            bubblesInit = true;
        }
        if (fill < 0.02f) return;
        float tx = -uy, ty = ux;
        int active = refilling ? BUBBLES : (int) (BUBBLES * (0.5f + 0.5f * fill));
        for (int i = 0; i < active; i++) {
            bp[i] += dt * 5f;
            float wob = (float) Math.sin(bp[i]) * 10f * dp;
            bx[i] += (ux * bs[i] + tx * wob) * dt;
            by[i] += (uy * bs[i] + ty * wob) * dt;
            float dot = bx[i] * ux + by[i] * uy;
            if (dot > d - br[i] || bx[i] < -10 || bx[i] > W + 10 || by[i] < -10 || by[i] > H + 10) {
                respawnBubble(i, d);
                continue;
            }
            canvas.drawCircle(bx[i], by[i], br[i], bubblePaint);
        }
    }

    private void drawText(Canvas canvas) {
        float cx = W / 2f;
        if (!refilling && fill <= 0f) {
            canvas.drawText("Cheers! 🍻", cx, H * 0.42f, textPaint);
            canvas.drawText("Tap or shake to pour another", cx, H * 0.42f + 34 * dp, subTextPaint);
            canvas.drawText("Beers finished: " + beers, cx, H * 0.42f + 62 * dp, subTextPaint);
        } else if (!refilling && hintAlpha > 0.01f) {
            int a = (int) (255 * hintAlpha);
            subTextPaint.setAlpha(a);
            textPaint.setAlpha(a);
            canvas.drawText("Tilt to drink 🍺", cx, H * 0.45f, textPaint);
            canvas.drawText("Tip the top of the phone toward your mouth", cx, H * 0.45f + 32 * dp, subTextPaint);
            subTextPaint.setAlpha(230);
            textPaint.setAlpha(255);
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
                    float p = (float) i / len;
                    float f = f0 + (f1 - f0) * p;
                    phase += 2 * Math.PI * f / RATE;
                    float env = (float) (Math.min(1.0, i / (0.004 * RATE)) * Math.exp(-p * 4));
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
                float hp = white - prev; // crude high-pass for a hissy fizz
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
