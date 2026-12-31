package org.gt3revisited.gt3r;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;

import java.io.IOException;
import java.io.InputStream;

/**
 * What lies behind the second screen's dashboard: soft drifting waves drawn here, in one of a few colours, or the
 * player's own picture (an animated GIF or WebP moves, Android 9 and later) or video. The choice is remembered.
 * Drawn and changed on the UI thread.
 */
final class SecondBackground {
    // The top and the bottom of the gradient behind the waves.
    private static final int[][] COLOURS = {
        {0xFF12448F, 0xFF040B1F}, // blue
        {0xFF701A29, 0xFF17040A}, // red
        {0xFF0F5F48, 0xFF03140F}, // green
        {0xFF47227F, 0xFF0E061F}, // violet
        {0xFF39414E, 0xFF08090C}, // graphite
    };

    // The waves' ribbons: the crest's height and swell (of the screen's height), the length of a wave (of its width),
    // the drift (radians a second), the phase, the ribbon's depth (of the height) and how bright its crest is.
    private static final float[][] RIBBONS = {
        {0.60f, 0.085f, 1.35f, 0.42f, 0.0f, 0.30f, 0.30f},
        {0.65f, 0.070f, 0.95f, -0.31f, 2.1f, 0.22f, 0.22f},
        {0.69f, 0.105f, 1.75f, 0.23f, 4.0f, 0.36f, 0.16f},
    };
    // A ribbon is a mesh: COLUMNS slices of ROWS points (clear, crest, body, clear again), each with its own opacity.
    private static final int COLUMNS = 56, ROWS = 4;

    private final Context context;
    private final SharedPreferences prefs;
    private final Runnable changed; // what is behind the dashboard is another thing now
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final float[] points = new float[(COLUMNS + 1) * ROWS * 2];
    private final int[] tints = new int[points.length]; // (drawVertices asks for as many as `points` has values)
    private final short[] triangles = new short[COLUMNS * (ROWS - 1) * 6];
    private final Path ribbon = new Path(); // (before Android 10)
    private Shader gradient;
    private int gradientWidth, gradientHeight, gradientColour;

    private int colour;
    private Uri file;        // the player's own; null: the waves
    private boolean video;   // `file` is a video
    private Drawable picture; // `file` read, when it is a picture

    SecondBackground(Context context, SharedPreferences prefs, Runnable changed) {
        this.context = context;
        this.prefs = prefs;
        this.changed = changed;
        for (int column = 0, n = 0; column < COLUMNS; ++column) {
            for (int row = 0; row + 1 < ROWS; ++row) {
                final short a = (short) (column * ROWS + row), b = (short) (a + 1);
                final short c = (short) (a + ROWS), d = (short) (c + 1);
                triangles[n++] = a;
                triangles[n++] = b;
                triangles[n++] = c;
                triangles[n++] = b;
                triangles[n++] = d;
                triangles[n++] = c;
            }
        }
        colour = Math.floorMod(prefs.getInt("colour", 0), COLOURS.length);
        final String saved = prefs.getString("background", null);
        use(saved == null ? null : Uri.parse(saved));
    }

    /** The waves are what shows (also while a picture is being read, or when the file cannot be). */
    boolean waves() {
        return !video && picture == null;
    }

    /** The player's video, or null. */
    Uri video() {
        return video ? file : null;
    }

    /** The player's picture or video from now on; null: the waves. */
    void choose(Uri chosen) {
        prefs.edit().putString("background", chosen == null ? null : chosen.toString()).apply();
        use(chosen);
        changed.run();
    }

    void nextColour() {
        colour = (colour + 1) % COLOURS.length;
        prefs.edit().putInt("colour", colour).apply();
    }

    /** The video would not play: the waves until another choice. */
    void videoFailed() {
        video = false;
        changed.run();
    }

    /** Whether `who` is the picture (the view that draws it lets it ask to be redrawn). */
    boolean owns(Drawable who) {
        return who == picture;
    }

    /** Nothing shows: an animated picture stops. */
    void rest() {
        if (picture instanceof Animatable) ((Animatable) picture).stop();
    }

    /** Draws the background into the view's canvas, darker during a race. A video is a view of its own, underneath. */
    void draw(Canvas canvas, int width, int height, boolean racing, Drawable.Callback view) {
        if (video) {
            canvas.drawColor(racing ? 0x8C000000 : 0x1F000000);
        } else if (picture != null) {
            if (picture.getCallback() != view) picture.setCallback(view);
            if (picture instanceof Animatable && !((Animatable) picture).isRunning()) ((Animatable) picture).start();
            canvas.drawColor(Color.BLACK);
            fill(canvas, picture, width, height);
            canvas.drawColor(racing ? 0x8C000000 : 0x1F000000);
        } else {
            drawWaves(canvas, width, height, SystemClock.uptimeMillis() / 1000.0);
            if (racing) canvas.drawColor(0x26000000);
        }
    }

    private void use(Uri chosen) {
        if (picture != null) {
            rest();
            picture.setCallback(null);
            picture = null;
        }
        file = chosen;
        video = false;
        if (chosen == null) return;
        String type = null;
        try {
            type = context.getContentResolver().getType(chosen);
        } catch (RuntimeException e) { // (the access was lost, or the provider is gone)
            Log.w("GT3R", "Second screen: cannot ask for " + chosen, e);
        }
        if (type != null && type.startsWith("video/")) video = true;
        else readPicture(chosen);
    }

    private void readPicture(Uri chosen) {
        new Thread(() -> {
            Drawable read = null;
            try {
                read = decode(chosen);
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                Log.w("GT3R", "Second screen: cannot read the picture", e);
            }
            final Drawable result = read;
            handler.post(() -> {
                if (result == null || !chosen.equals(file)) return;
                picture = result;
                changed.run();
            });
        }, "second-background").start();
    }

    // The picture, no larger than a handheld's screen needs.
    private Drawable decode(Uri chosen) throws IOException {
        final ContentResolver files = context.getContentResolver();
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeDrawable(ImageDecoder.createSource(files, chosen), (decoder, info, source) -> {
                decoder.setTargetSampleSize(sample(info.getSize().getWidth(), info.getSize().getHeight()));
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });
        }
        final BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream in = files.openInputStream(chosen)) {
            BitmapFactory.decodeStream(in, null, options);
        }
        options.inSampleSize = sample(options.outWidth, options.outHeight);
        options.inJustDecodeBounds = false;
        try (InputStream in = files.openInputStream(chosen)) {
            final Bitmap bitmap = BitmapFactory.decodeStream(in, null, options);
            return bitmap == null ? null : new BitmapDrawable(context.getResources(), bitmap);
        }
    }

    private static int sample(int width, int height) {
        int sample = 1;
        while (width / (sample * 2) >= 1280 && height / (sample * 2) >= 960) sample *= 2;
        return sample;
    }

    // Fills width x height with the picture, cut at the sides or at the top and bottom.
    private static void fill(Canvas canvas, Drawable picture, int width, int height) {
        final int w = picture.getIntrinsicWidth(), h = picture.getIntrinsicHeight();
        if (w > 0 && h > 0) {
            final float scale = Math.max((float) width / w, (float) height / h);
            final int across = Math.round(w * scale), down = Math.round(h * scale);
            final int left = (width - across) / 2, top = (height - down) / 2;
            picture.setBounds(left, top, left + across, top + down);
        } else {
            picture.setBounds(0, 0, width, height);
        }
        picture.draw(canvas);
    }

    // ---- the waves

    private void drawWaves(Canvas canvas, int width, int height, double time) {
        if (gradient == null || gradientWidth != width || gradientHeight != height || gradientColour != colour) {
            gradient = new LinearGradient(0, 0, width * 0.35f, height, COLOURS[colour][0], COLOURS[colour][1],
                    Shader.TileMode.CLAMP);
            gradientWidth = width;
            gradientHeight = height;
            gradientColour = colour;
        }
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        paint.setShader(gradient);
        canvas.drawRect(0, 0, width, height, paint);
        paint.setShader(null);
        for (final float[] r : RIBBONS) drawRibbon(canvas, r, width, height, time);
        // Glints drifting along.
        final float unit = Math.min(width, height);
        for (int i = 1; i <= 18; ++i) {
            final double seed = i * 0.6180339887;
            final double x = part(seed + time * (0.008 + 0.010 * part(seed * 7.3)));
            final double y = 0.50 + 0.32 * part(seed * 3.7) + 0.02 * Math.sin(time * 0.6 + i);
            final double glint = 0.5 + 0.5 * Math.sin(time * (0.7 + part(seed * 5.1)) + i * 2.4);
            paint.setColor(white(0.6 * glint * glint));
            canvas.drawCircle((float) (x * width), (float) (y * height),
                    unit * (float) (0.0018 + 0.0022 * part(seed * 11.9)), paint);
        }
    }

    private void drawRibbon(Canvas canvas, float[] r, int width, int height, double time) {
        final double base = r[0] * height, swell = r[1] * height, length = r[2] * width, drift = r[3], phase = r[4];
        final double depth = r[5] * height, bright = r[6];
        for (int column = 0; column <= COLUMNS; ++column) {
            final double x = (double) width * column / COLUMNS, turn = 2 * Math.PI * x / length;
            final double crest = base + swell * Math.sin(turn + drift * time + phase)
                    + 0.45 * swell * Math.sin(turn / 0.53 - drift * 1.7 * time + phase * 2);
            final double deep = depth * (0.65 + 0.35 * Math.sin(turn / 1.4 - drift * 0.8 * time + phase));
            final int first = column * ROWS;
            set(first, x, crest - 2.5, 0);
            set(first + 1, x, crest, bright);
            set(first + 2, x, crest + deep * 0.3, bright * 0.35);
            set(first + 3, x, crest + deep, 0);
        }
        paint.setColor(Color.WHITE);
        if (Build.VERSION.SDK_INT >= 29) { // (hardware canvases draw meshes from Android 10)
            canvas.drawVertices(Canvas.VertexMode.TRIANGLES, points.length, points, 0, null, 0, tints, 0, triangles, 0,
                    triangles.length, paint);
            return;
        }
        ribbon.reset();
        ribbon.moveTo(points[2], points[3]);
        for (int column = 1; column <= COLUMNS; ++column)
            ribbon.lineTo(points[(column * ROWS + 1) * 2], points[(column * ROWS + 1) * 2 + 1]);
        for (int column = COLUMNS; column >= 0; --column)
            ribbon.lineTo(points[(column * ROWS + 2) * 2], points[(column * ROWS + 2) * 2 + 1]);
        ribbon.close();
        paint.setColor(white(bright * 0.5));
        canvas.drawPath(ribbon, paint);
    }

    private void set(int point, double x, double y, double opacity) {
        points[point * 2] = (float) x;
        points[point * 2 + 1] = (float) y;
        tints[point] = white(opacity);
    }

    private static int white(double opacity) {
        return (int) Math.round(Math.max(0, Math.min(1, opacity)) * 255) << 24 | 0xFFFFFF;
    }

    private static double part(double value) {
        return value - Math.floor(value);
    }

    // ---- the video

    /** The player's video, under the dashboard: silent, looping, cut to fill the screen. UI thread. */
    static final class Video extends TextureView implements TextureView.SurfaceTextureListener {
        private final Runnable failed;
        private MediaPlayer player;
        private Surface surface;
        private Uri file;
        private boolean paused, prepared;

        Video(Context context, Runnable failed) {
            super(context);
            this.failed = failed;
            setSurfaceTextureListener(this);
            setVisibility(GONE);
        }

        /** Plays `chosen`; null: nothing. */
        void play(Uri chosen) {
            if (chosen != null && chosen.equals(file) && player != null) return;
            release();
            file = chosen;
            setVisibility(chosen == null ? GONE : VISIBLE);
            open();
        }

        void pause(boolean pause) {
            paused = pause;
            if (player == null || !prepared) return;
            if (pause) player.pause();
            else player.start();
        }

        void release() {
            prepared = false;
            if (player != null) player.release();
            player = null;
            if (surface != null) surface.release();
            surface = null;
        }

        private void open() {
            final SurfaceTexture texture = getSurfaceTexture();
            if (file == null || player != null || texture == null) return; // (no surface yet: it comes)
            final MediaPlayer opened = new MediaPlayer();
            player = opened;
            surface = new Surface(texture);
            try {
                opened.setDataSource(getContext(), file);
                opened.setSurface(surface);
                opened.setLooping(true);
                opened.setVolume(0, 0); // (the game's sound alone)
                opened.setOnVideoSizeChangedListener((p, width, height) -> crop(width, height));
                opened.setOnPreparedListener(p -> {
                    if (player != p) return;
                    prepared = true;
                    crop(p.getVideoWidth(), p.getVideoHeight());
                    if (!paused) p.start();
                });
                opened.setOnErrorListener((p, what, extra) -> {
                    if (player == p) fail();
                    return true;
                });
                opened.prepareAsync();
            } catch (IOException | RuntimeException e) {
                Log.w("GT3R", "Second screen: cannot play the video", e);
                fail();
            }
        }

        private void fail() {
            release();
            file = null;
            setVisibility(GONE);
            failed.run();
        }

        private void crop(int width, int height) {
            final int w = getWidth(), h = getHeight();
            if (width <= 0 || height <= 0 || w <= 0 || h <= 0) return;
            final float across = (float) w / width, down = (float) h / height, scale = Math.max(across, down);
            final Matrix matrix = new Matrix();
            matrix.setScale(scale / across, scale / down, w / 2f, h / 2f);
            setTransform(matrix);
        }

        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
            open();
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
            if (prepared) crop(player.getVideoWidth(), player.getVideoHeight());
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
            release();
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
    }
}
