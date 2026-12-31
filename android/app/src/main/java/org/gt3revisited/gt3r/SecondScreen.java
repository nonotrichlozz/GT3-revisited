package org.gt3revisited.gt3r;

import android.app.Presentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * A dual-screen handheld's second screen: during a race the rear-view mirror, the circuit, the tachometer, the speed,
 * the gear, the lap, the position, the times and the tyre gauge, over a background (SecondBackground). Native code
 * sends the data (src/platform/second_screen.cpp).
 * During a race a tap switches the circuit between the drawn road and the game's own map picture. Between races, two
 * buttons choose the background and a tap changes the waves' colour. A long press turns the second screen off (the
 * race's picture then keeps its mini-map and meters) and on again. The choices are remembered.
 */
final class SecondScreen {
    private static final long IDLE_AFTER_MS = 1500; // no frame for this long: the race is over or left

    private static final class Course {
        final Bitmap map;   // the game's map picture, or null
        final float[] line; // the road's centre line in its pixels: x, y pairs, a closed loop from the start line

        Course(Bitmap map, float[] line) {
            this.map = map;
            this.line = line;
        }
    }

    private final GT3Activity activity;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;
    private final boolean french = "fr".equals(Locale.getDefault().getLanguage());

    // Written by the game's thread, drawn by the UI thread.
    private volatile Course course;
    private volatile float[] frame; // second_screen.cpp's values
    private volatile long frameTime;
    private long nextTry; // (the game's thread alone)
    private final Bitmap[] mirrors = new Bitmap[3]; // filled in turn, so the one being drawn is left alone
    private int mirrorNext;                         // (the game's thread alone)
    private volatile Bitmap mirrorPicture;
    private volatile long mirrorTime;

    private volatile Dash dash; // the view on the second screen while the panel is up
    private volatile boolean off, mapPicture;
    private Panel panel;     // (the UI thread alone, as `stopped`)
    private boolean stopped; // the activity is not visible
    private final SecondBackground background;

    SecondScreen(GT3Activity activity) {
        this.activity = activity;
        prefs = activity.getSharedPreferences("second_screen", Context.MODE_PRIVATE);
        off = prefs.getBoolean("off", false);
        mapPicture = prefs.getBoolean("map_picture", false);
        background = new SecondBackground(activity, prefs, () -> {
            if (panel != null) panel.refresh();
        });
    }

    /** The picture or video just picked for the background (UI thread). */
    void chooseBackground(android.net.Uri chosen) {
        background.choose(chosen);
    }

    /** The race's course (game thread). `pixels` are ARGB, empty where the course has no map picture. */
    void course(int[] pixels, int width, int height, float[] line) {
        Bitmap map = width > 0 && height > 0 && pixels.length == width * height
                ? Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888) : null;
        course = new Course(map, line);
    }

    /** The rear-view mirror's picture (game thread): RGBA bytes, the top row first; copied here. */
    void mirror(ByteBuffer rgba, int width, int height) {
        if (width <= 0 || height <= 0 || rgba.capacity() < 4 * width * height) return;
        Bitmap next = mirrors[mirrorNext];
        if (next == null || next.getWidth() != width || next.getHeight() != height)
            next = mirrors[mirrorNext] = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        rgba.rewind();
        next.copyPixelsFromBuffer(rgba);
        mirrorNext = (mirrorNext + 1) % mirrors.length;
        mirrorPicture = next;
        mirrorTime = SystemClock.uptimeMillis();
    }

    /** One frame of the race (game thread): true while the second screen shows it. */
    boolean frame(float[] values) {
        frame = values;
        long now = SystemClock.uptimeMillis();
        frameTime = now;
        Dash view = dash;
        if (view != null) {
            if (!off) view.postInvalidate();
            return !off;
        }
        if (now >= nextTry) { // (no second screen, or not up yet: looked for once a second)
            nextTry = now + 1000;
            handler.post(this::open);
        }
        return false;
    }

    /** The activity is no longer visible (UI thread). */
    void stop() {
        stopped = true;
        if (panel != null) {
            panel.film.release();
            panel.dismiss();
        }
        panel = null;
        dash = null;
    }

    /** The activity is in front (UI thread): the second screen shows from now on, menus included. */
    void start() {
        stopped = false;
        handler.post(this::open);
    }

    private void open() {
        if (panel != null || stopped || activity.isFinishing() || activity.isDestroyed()) return;
        Display display = pick();
        if (display == null) return;
        try {
            Panel shown = new Panel(activity, display);
            shown.setOnDismissListener(d -> { // (also when the screen is unplugged)
                shown.film.release();
                if (panel == shown) {
                    panel = null;
                    dash = null;
                }
            });
            shown.show();
            panel = shown;
            dash = shown.view;
        } catch (RuntimeException e) { // (the display went away, or the system refuses one for now)
            Log.w("GT3R", "Second screen: cannot show", e);
        }
    }

    private Display pick() {
        DisplayManager displays = activity.getSystemService(DisplayManager.class);
        int own = activity.getWindowManager().getDefaultDisplay().getDisplayId();
        Display found = smallest(displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION), own);
        // (some handhelds do not list their second panel as a presentation display)
        return found != null ? found : smallest(displays.getDisplays(), own);
    }

    // The smallest usable display other than the game's own (a docked television is larger than a handheld's panel).
    private static Display smallest(Display[] all, int own) {
        Display best = null;
        long bestArea = Long.MAX_VALUE;
        DisplayMetrics metrics = new DisplayMetrics();
        for (Display d : all) {
            if (d.getDisplayId() == own || d.getState() == Display.STATE_OFF
                    || (d.getFlags() & Display.FLAG_PRIVATE) != 0) continue;
            d.getRealMetrics(metrics);
            long area = (long) metrics.widthPixels * metrics.heightPixels;
            if (area < bestArea) {
                best = d;
                bestArea = area;
            }
        }
        return best;
    }

    private final class Panel extends Presentation {
        final Dash view;
        final SecondBackground.Video film; // under the dashboard

        Panel(Context context, Display display) {
            super(context, display, R.style.AppTheme);
            view = new Dash(getContext());
            film = new SecondBackground.Video(getContext(), background::videoFailed);
        }

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            Window window = getWindow();
            // Not focusable: a touch here must not take the controller away from the game.
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
            window.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            setCancelable(false);
            FrameLayout layers = new FrameLayout(getContext());
            layers.addView(film, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            layers.addView(view, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            setContentView(layers);
            view.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            refresh();
        }

        /** After a change of background, or of on and off. */
        void refresh() {
            film.pause(off);
            film.play(background.video());
            view.invalidate();
        }
    }

    /** The dashboard. */
    private final class Dash extends View {
        private static final int CARD = 0xD914171C; // (the background shows through a little)
        private static final int LINE = 0xFF2A303A;
        private static final int ROAD = 0xFFD7DCE4;
        private static final int AMBER = 0xFFFFB300;
        private static final int RED = 0xFFE5322D;
        private static final int GREY = 0xFF8A93A1;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Typeface figures = Typeface.create("sans-serif-condensed", Typeface.BOLD_ITALIC);
        private final Typeface labels = Typeface.create("sans-serif-condensed", Typeface.BOLD);
        private final RectF rect = new RectF();
        private final Matrix toCircuit = new Matrix(); // map pixels to `circuit`
        private final Matrix toView = new Matrix();    // map pixels to the view
        private final Path corners = new Path();       // the mirror's picture, rounded

        private Bitmap circuit; // the road or the map picture, drawn once per course, size and choice
        private Course circuitCourse;
        private boolean circuitPicture;
        private float roadWidth;

        private final RectF pick = new RectF(), waves = new RectF(); // the buttons between races
        private float downX, downY;

        Dash(Context context) {
            super(context);
            setOnClickListener(v -> {
                if (off) return;
                if (!racing()) {
                    if (pick.contains(downX, downY)) activity.pickSecondBackground();
                    else if (waves.contains(downX, downY)) background.choose(null);
                    else if (background.waves()) background.nextColour();
                    invalidate();
                    return;
                }
                mapPicture = !mapPicture;
                prefs.edit().putBoolean("map_picture", mapPicture).apply();
                invalidate();
            });
            setOnLongClickListener(v -> {
                off = !off;
                prefs.edit().putBoolean("off", off).apply();
                if (panel != null) panel.refresh();
                invalidate();
                return true;
            });
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downX = event.getX();
                downY = event.getY();
            }
            return super.onTouchEvent(event);
        }

        @Override
        protected boolean verifyDrawable(Drawable who) { // (an animated background asks to be redrawn)
            return background.owns(who) || super.verifyDrawable(who);
        }

        private boolean racing() {
            final float[] v = frame;
            return v != null && v.length >= 13 && course != null
                    && SystemClock.uptimeMillis() - frameTime <= IDLE_AFTER_MS;
        }

        // Between races: the background's buttons over it.
        private void drawIdle(Canvas canvas, float w, float h, float unit) {
            if (background.waves()) {
                centred(canvas, "GT3", w / 2, h * 0.34f, unit * 0.2f, 0x66FFFFFF, figures);
                centred(canvas, french ? "Toucher le fond : autre couleur" : "Tap the background: another colour",
                        w / 2, h - unit * 0.2f, unit * 0.038f, 0xB3FFFFFF, labels);
            }
            final float height = unit * 0.1f, width = w * 0.43f, gap = w * 0.03f, top = h - height - unit * 0.05f;
            pick.set(w / 2 - gap / 2 - width, top, w / 2 - gap / 2, top + height);
            waves.set(w / 2 + gap / 2, top, w / 2 + gap / 2 + width, top + height);
            drawButton(canvas, pick, french ? "MA PHOTO OU VIDÉO" : "MY PICTURE OR VIDEO");
            drawButton(canvas, waves, french ? "VAGUES" : "WAVES");
        }

        private void drawButton(Canvas canvas, RectF button, String text) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(CARD);
            canvas.drawRoundRect(button, button.height() / 2, button.height() / 2, paint);
            centred(canvas, text, button.centerX(), button.centerY() + button.height() * 0.13f,
                    button.height() * 0.36f, Color.WHITE, labels);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            final int w = getWidth(), h = getHeight();
            final float unit = Math.min(w, h);
            if (off) {
                background.rest();
                canvas.drawColor(Color.BLACK);
                centred(canvas, french ? "Second écran désactivé" : "Second screen off", w / 2f, h / 2f, unit * 0.06f,
                        GREY, labels);
                centred(canvas, french ? "Appui long pour le réactiver" : "Long press to turn it on", w / 2f,
                        h / 2f + unit * 0.09f, unit * 0.045f, GREY, labels);
                return;
            }
            final boolean racing = racing();
            background.draw(canvas, w, h, racing, this);
            if (!racing) {
                drawIdle(canvas, w, h, unit);
                if (background.waves()) postInvalidateDelayed(33); // (the waves move between races too)
                return;
            }
            final float[] v = frame;
            final Course c = course;
            final float speed = v[0], rpm = v[2], max = Math.max(1000f, v[3]), shift = v[4];
            final boolean imperial = v[1] != 0;
            final int gear = (int) v[5], lap = (int) v[6], laps = (int) v[7], position = (int) v[8], cars = (int) v[9];
            final int count = (int) v[10], lines = (int) v[11], tyres = (int) v[12];
            // Then, in this order: the times (three values a line), the tyres' colours, the cars and the marks.
            final int tyresAt = 13 + 3 * lines, carsAt = tyresAt + tyres;
            if (count < 0 || lines < 0 || tyres < 0 || v.length < carsAt + 2 * count) return;

            // The rear-view mirror across the top (while pictures of it arrive: every view has it here).
            // A wide screen: the circuit on the left, the meters on the right. Else: the circuit on top.
            final float pad = unit * 0.035f;
            final Bitmap back = mirrorPicture;
            final float top = back != null && SystemClock.uptimeMillis() - mirrorTime <= IDLE_AFTER_MS
                    ? drawMirror(canvas, back, w, h, pad) + pad : pad;
            final boolean wide = w >= h * 1.25f;
            final RectF map = new RectF(), dial = new RectF(), boxes = new RectF();
            if (wide) {
                final float split = w * 0.57f;
                map.set(pad, top, split - pad / 2, h - pad);
                dial.set(split + pad / 2, top, w - pad, h * 0.74f);
                boxes.set(split + pad / 2, h * 0.74f + pad, w - pad, h - pad);
            } else {
                final float split = h * 0.56f;
                map.set(pad, top, w - pad, split);
                dial.set(pad, split + pad, w * 0.62f, h - pad);
                boxes.set(w * 0.62f + pad, split + pad, w - pad, h - pad);
            }
            if (lines > 0) { // the times under the circuit, level with the lap and the position
                final RectF times = new RectF(map);
                times.top = wide ? boxes.top : map.bottom - h * 0.13f;
                map.bottom = times.top - pad;
                drawTimes(canvas, times, v, 13, lines, imperial);
            }
            drawCircuit(canvas, c, map);
            drawCars(canvas, v, carsAt, count);
            if (tyres == 4) drawTyres(canvas, map, v, tyresAt);
            drawDial(canvas, dial, speed, imperial, rpm, max, shift, gear);
            drawBoxes(canvas, boxes, wide, lap, laps, position, cars);
            postInvalidateDelayed(IDLE_AFTER_MS + 100); // (to the idle picture once the frames stop)
        }

        // ---- the rear-view mirror

        // Draws the mirror, framed, at the top in the middle; returns its frame's bottom.
        private float drawMirror(Canvas canvas, Bitmap picture, int w, int h, float pad) {
            final float frame = pad * 0.3f, ratio = (float) picture.getWidth() / picture.getHeight();
            final float tall = Math.min(h * 0.2f, (w - 2 * pad - 2 * frame) / ratio), wide = tall * ratio;
            rect.set((w - wide) / 2 - frame, pad * 0.6f, (w + wide) / 2 + frame, pad * 0.6f + tall + 2 * frame);
            final float bottom = rect.bottom, round = tall * 0.16f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFF0C0E11);
            canvas.drawRoundRect(rect, round, round, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(frame * 0.3f);
            paint.setColor(LINE);
            canvas.drawRoundRect(rect, round, round, paint);
            rect.inset(frame, frame);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);
            corners.reset();
            corners.addRoundRect(rect, round - frame, round - frame, Path.Direction.CW);
            canvas.save();
            canvas.clipPath(corners);
            canvas.drawBitmap(picture, null, rect, paint);
            canvas.restore();
            return bottom;
        }

        // ---- the circuit

        private void drawCircuit(Canvas canvas, Course c, RectF area) {
            final int w = Math.max(1, (int) area.width()), h = Math.max(1, (int) area.height());
            final boolean picture = c.map != null && (mapPicture || c.line.length < 6);
            if (circuit == null || circuitCourse != c || circuitPicture != picture || circuit.getWidth() != w
                    || circuit.getHeight() != h) {
                circuit = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                circuitCourse = c;
                circuitPicture = picture;
                buildCircuit(new Canvas(circuit), c, w, h, picture);
            }
            toView.set(toCircuit);
            toView.postTranslate(area.left, area.top);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);
            canvas.drawBitmap(circuit, area.left, area.top, paint);
        }

        // Draws the circuit into `into` and sets toCircuit.
        private void buildCircuit(Canvas into, Course c, int w, int h, boolean picture) {
            float left = Float.MAX_VALUE, top = Float.MAX_VALUE, right = -Float.MAX_VALUE, bottom = -Float.MAX_VALUE;
            for (int i = 0; i + 1 < c.line.length; i += 2) {
                left = Math.min(left, c.line[i]);
                right = Math.max(right, c.line[i]);
                top = Math.min(top, c.line[i + 1]);
                bottom = Math.max(bottom, c.line[i + 1]);
            }
            if (right <= left || bottom <= top) { // (no road line: the whole picture)
                left = top = 0;
                right = c.map != null ? c.map.getWidth() : 1;
                bottom = c.map != null ? c.map.getHeight() : 1;
            }
            final float scale = 0.9f * Math.min(w / (right - left), h / (bottom - top));
            toCircuit.reset();
            toCircuit.postTranslate(-(left + right) / 2, -(top + bottom) / 2);
            toCircuit.postScale(scale, scale);
            toCircuit.postTranslate(w / 2f, h / 2f);
            roadWidth = Math.max(5f, Math.min(w, h) * 0.022f);
            if (picture) {
                into.drawBitmap(c.map, toCircuit, paint);
                return;
            }
            if (c.line.length < 6) return;
            final float[] at = c.line.clone();
            toCircuit.mapPoints(at);
            final Path road = new Path();
            road.moveTo(at[0], at[1]);
            for (int i = 2; i + 1 < at.length; i += 2) road.lineTo(at[i], at[i + 1]);
            road.close();
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(roadWidth * 1.9f);
            paint.setColor(LINE);
            into.drawPath(road, paint);
            paint.setStrokeWidth(roadWidth);
            paint.setColor(ROAD);
            into.drawPath(road, paint);
            // The start line, across the road at the loop's first point.
            final int ahead = Math.min(at.length - 2, 6);
            final float dx = at[ahead] - at[0], dy = at[ahead + 1] - at[1];
            final float length = (float) Math.hypot(dx, dy);
            if (length > 0) {
                final float nx = -dy / length * roadWidth * 1.6f, ny = dx / length * roadWidth * 1.6f;
                paint.setStrokeCap(Paint.Cap.BUTT);
                paint.setStrokeWidth(roadWidth * 0.7f);
                paint.setColor(RED);
                into.drawLine(at[0] - nx, at[1] - ny, at[0] + nx, at[1] + ny, paint);
            }
        }

        private void dot(Canvas canvas, float x, float y, float radius, int fill, int ring) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(ring);
            canvas.drawCircle(x, y, radius * 1.4f, paint);
            paint.setColor(fill);
            canvas.drawCircle(x, y, radius, paint);
        }

        private void drawCars(Canvas canvas, float[] v, int from, int count) {
            final float[] at = new float[v.length - from];
            System.arraycopy(v, from, at, 0, at.length);
            if (at.length % 2 != 0) return;
            toView.mapPoints(at);
            // A point-to-point section: its start green, its finish amber.
            if (at.length >= 2 * count + 4) {
                dot(canvas, at[2 * count], at[2 * count + 1], roadWidth * 0.7f, 0xFF2ECC71, Color.BLACK);
                dot(canvas, at[2 * count + 2], at[2 * count + 3], roadWidth * 0.7f, AMBER, Color.BLACK);
            }
            for (int i = 1; i < count; ++i)
                dot(canvas, at[2 * i], at[2 * i + 1], roadWidth * 0.65f, 0xFF4FA8FF, Color.BLACK);
            if (count > 0) dot(canvas, at[0], at[1], roadWidth * 0.95f, 0xFFFF3B30, Color.WHITE); // the player on top
        }

        // ---- the meters

        private void drawDial(Canvas canvas, RectF area, float speed, boolean imperial, float rpm, float max,
                float shift, int gear) {
            final float cx = area.centerX(), cy = area.centerY();
            final float r = Math.min(area.width(), area.height()) / 2 * 0.97f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(CARD);
            canvas.drawCircle(cx, cy, r, paint);

            // 270 degrees from the bottom left, clockwise.
            final float from = 135, sweep = 270;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.BUTT);
            paint.setStrokeWidth(r * 0.09f);
            rect.set(cx - r * 0.91f, cy - r * 0.91f, cx + r * 0.91f, cy + r * 0.91f);
            paint.setColor(LINE);
            canvas.drawArc(rect, from, sweep, false, paint);
            final boolean redBand = shift > 0 && shift < max;
            if (redBand) {
                paint.setColor(0xFF6E1F1C);
                canvas.drawArc(rect, from + sweep * shift / max, sweep * (1 - shift / max), false, paint);
            }
            final float turn = sweep * Math.max(0, Math.min(1, rpm / max));
            paint.setColor(redBand && rpm >= shift ? RED : Color.WHITE);
            canvas.drawArc(rect, from, turn, false, paint);

            // Marks and figures, in thousands of rpm (every other figure on a long scale).
            final int thousands = Math.round(max / 1000);
            for (int i = 0; i <= thousands; ++i) {
                final double a = Math.toRadians(from + sweep * i / thousands);
                final float ux = (float) Math.cos(a), uy = (float) Math.sin(a);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(r * 0.018f);
                paint.setColor(redBand && i * 1000 >= shift ? RED : GREY);
                canvas.drawLine(cx + ux * r * 0.78f, cy + uy * r * 0.78f, cx + ux * r * 0.84f, cy + uy * r * 0.84f, paint);
                if (thousands <= 12 || i % 2 == 0)
                    centred(canvas, Integer.toString(i), cx + ux * r * 0.66f, cy + uy * r * 0.66f + r * 0.045f,
                            r * 0.12f, redBand && i * 1000 >= shift ? RED : GREY, labels);
            }
            // The needle, short: the middle is the gear's.
            final double a = Math.toRadians(from + turn);
            final float ux = (float) Math.cos(a), uy = (float) Math.sin(a);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(r * 0.04f);
            paint.setColor(0xFFFF6A3D);
            canvas.drawLine(cx + ux * r * 0.74f, cy + uy * r * 0.74f, cx + ux * r * 0.97f, cy + uy * r * 0.97f, paint);

            // The gear, on a light that blinks past the shift point.
            final boolean shiftNow = redBand && rpm >= shift && (SystemClock.uptimeMillis() / 90 & 1) == 0;
            if (shiftNow) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(RED);
                canvas.drawCircle(cx, cy - r * 0.08f, r * 0.34f, paint);
            }
            final String g = gear < 0 ? "R" : gear == 0 ? "N" : Integer.toString(gear);
            centred(canvas, g, cx, cy + r * 0.13f, r * 0.6f, shiftNow ? Color.WHITE : gear < 0 ? RED : AMBER, figures);
            centred(canvas, Integer.toString(Math.round(speed)), cx, cy + r * 0.6f, r * 0.36f, Color.WHITE, figures);
            centred(canvas, imperial ? "mph" : "km/h", cx, cy + r * 0.76f, r * 0.12f, GREY, labels);
        }

        // The times column (race::HudTime): the run's own times in a row, then the list of the last laps or the
        // licence's target times in a second one. Each line is a kind, a lap number and a value.
        private void drawTimes(Canvas canvas, RectF area, float[] v, int from, int lines, boolean imperial) {
            int upper = 0;
            for (int i = 0; i < lines; ++i)
                if (!second((int) v[from + 3 * i])) ++upper;
            final int lower = lines - upper, rows = (upper > 0 ? 1 : 0) + (lower > 0 ? 1 : 0);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(CARD);
            final float round = area.height() * 0.14f;
            canvas.drawRoundRect(area, round, round, paint);
            final float rowHeight = area.height() / rows;
            int above = 0, below = 0;
            for (int i = 0; i < lines; ++i) {
                final int at = from + 3 * i, kind = (int) v[at], lap = (int) v[at + 1], value = (int) v[at + 2];
                final boolean low = second(kind);
                final int column = low ? below++ : above++, columns = low ? lower : upper;
                final float width = area.width() / columns, x = area.left + width * (column + 0.5f);
                final float top = area.top + (low && upper > 0 ? rowHeight : 0);
                final float small = Math.min(rowHeight * 0.2f, width * 0.13f);
                final float big = Math.min(rowHeight * 0.42f, width * 0.23f);
                centred(canvas, lineLabel(kind, lap), x, top + rowHeight * 0.36f, small, lineColour(kind), labels);
                final boolean current = kind == 5 || kind == 10; // the lap being run
                centred(canvas, lineValue(kind, value, imperial), x, top + rowHeight * 0.8f, big,
                        current ? AMBER : Color.WHITE, figures);
            }
        }

        // (TimeLine::LapTimes, and the licence targets)
        private boolean second(int kind) {
            return kind == 1 || kind >= 100;
        }

        private String lineLabel(int kind, int lap) {
            switch (kind) {
                case 1: return (french ? "TOUR " : "LAP ") + lap;
                case 2: case 14: return "TOTAL";
                case 3: case 6: case 12: return french ? "MEILLEUR" : "BEST";
                case 4: return french ? "DERNIER" : "LAST";
                case 5: case 10: return french ? "CHRONO" : "TIME";
                case 7: case 8: case 11: return "RECORD";
                case 9: return "P.P.";
                case 13: return french ? "LE PLUS RAPIDE" : "FASTEST";
                case 100: return french ? "OR" : "GOLD";
                case 101: return french ? "ARGENT" : "SILVER";
                case 102: return "BRONZE";
                default: return "";
            }
        }

        private int lineColour(int kind) {
            switch (kind) {
                case 100: return 0xFFFFD24A;
                case 101: return 0xFFD5DCE6;
                case 102: return 0xFFE09A5B;
                default: return GREY;
            }
        }

        // A time in milliseconds, or a speed line's (11, 12) tenths; below 0: dashes, as the race's own display.
        private String lineValue(int kind, int value, boolean imperial) {
            if (kind == 11 || kind == 12)
                return value < 0 ? "---.-" : value / 10 + "." + value % 10 + (imperial ? " mph" : " km/h");
            if (value < 0) return "-'--.---";
            return String.format(Locale.US, "%d'%02d.%03d", value / 60000, value / 1000 % 60, value % 1000);
        }

        // The tyre gauge, four tyres in their wear colour, in the circuit's lower right corner.
        private void drawTyres(Canvas canvas, RectF area, float[] v, int from) {
            final float wide = area.height() * 0.045f, tall = wide * 1.7f, gap = wide * 0.45f;
            for (int i = 0; i < 4; ++i) {
                final float left = area.right - (2 - i % 2) * (wide + gap);
                final float top = area.bottom - (2 - i / 2) * (tall + gap);
                rect.set(left, top, left + wide, top + tall);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xFF000000 | (int) v[from + i]);
                canvas.drawRoundRect(rect, wide * 0.3f, wide * 0.3f, paint);
            }
        }

        private void drawBoxes(Canvas canvas, RectF area, boolean wide, int lap, int laps, int position, int cars) {
            final boolean hasLap = lap > 0, hasPosition = position > 0;
            final int n = (hasLap ? 1 : 0) + (hasPosition ? 1 : 0);
            if (n == 0) return;
            final float gap = Math.min(area.width(), area.height()) * 0.08f;
            final RectF box = new RectF(area);
            if (n == 2) {
                if (wide) box.right = area.centerX() - gap / 2;
                else box.bottom = area.centerY() - gap / 2;
            }
            if (hasLap) {
                drawBox(canvas, box, french ? "TOUR" : "LAP", Integer.toString(lap), laps > 0 ? "/" + laps : "");
                if (n == 2) {
                    if (wide) box.offsetTo(area.centerX() + gap / 2, area.top);
                    else box.offsetTo(area.left, area.centerY() + gap / 2);
                }
            }
            if (hasPosition)
                drawBox(canvas, box, french ? "PLACE" : "POS", Integer.toString(position), "/" + cars);
        }

        private void drawBox(Canvas canvas, RectF box, String label, String value, String total) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(CARD);
            final float round = box.height() * 0.14f;
            canvas.drawRoundRect(box, round, round, paint);
            centred(canvas, label, box.centerX(), box.top + box.height() * 0.28f, box.height() * 0.2f, GREY, labels);
            final float big = Math.min(box.height() * 0.56f, box.width() * 0.34f);
            paint.setTypeface(figures);
            paint.setTextSize(big);
            final float first = paint.measureText(value);
            paint.setTextSize(big * 0.62f);
            final float second = paint.measureText(total);
            float x = box.centerX() - (first + second) / 2;
            final float base = box.top + box.height() * 0.83f;
            paint.setTextAlign(Paint.Align.LEFT);
            paint.setTextSize(big);
            paint.setColor(Color.WHITE);
            canvas.drawText(value, x, base, paint);
            paint.setTextSize(big * 0.62f);
            paint.setColor(GREY);
            canvas.drawText(total, x + first, base, paint);
        }

        private void centred(Canvas canvas, String text, float x, float baseline, float size, int colour, Typeface face) {
            paint.setStyle(Paint.Style.FILL);
            paint.setTypeface(face);
            paint.setTextSize(size);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setColor(colour);
            canvas.drawText(text, x, baseline, paint);
        }
    }
}
