package com.screenguard.tv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioManager;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.nio.ByteBuffer;

/**
 * Captures the screen at low resolution, runs the detectors a few times per second and covers
 * the whole screen with a black overlay (and mutes) while unsuitable content is on screen.
 *
 * Because the overlay itself is captured, the service cannot see the video while it is blocking.
 * After the hold time it "peeks": the overlay is made 85% opaque (the picture stays very dark for
 * the viewer), the captured frame is brightened back up and checked again.
 */
public class GuardService extends Service {
    static final String EXTRA_CODE = "code";
    static final String EXTRA_DATA = "data";
    private static final String TAG = "ScreenGuard";
    private static final String CHANNEL = "guard";

    private static final long INTERVAL_MS = 250;
    private static final int CAPTURE_WIDTH = 480;
    private static final float PEEK_ALPHA = 0.85f;
    private static final float PEEK_GAIN = 1f / (1f - PEEK_ALPHA);

    /** Thresholds per sensitivity (low, medium, high). */
    private static final float[] NUDITY_T = {0.60f, 0.45f, 0.30f};
    private static final float[] VIOLENCE_T = {0.85f, 0.70f, 0.55f};

    static volatile boolean running = false;

    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread worker;
    private Handler bg;

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private int capW, capH;
    private Bitmap frame;
    private ByteBuffer padded;

    private NudityDetector nudity;
    private ViolenceDetector violence;

    private WindowManager wm;
    private View overlay;
    private boolean overlayShown;

    // Accessed only on the worker thread.
    private boolean blocked, peeking;
    private long blockedUntil;
    private int peekWaits;
    private boolean muted;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || projection != null) return START_NOT_STICKY;
        startInForeground();

        int code = intent.getIntExtra(EXTRA_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        try {
            projection = (data == null) ? null : mpm.getMediaProjection(code, data);
        } catch (Exception e) {
            Log.e(TAG, "getMediaProjection failed", e);
        }
        if (projection == null) {
            toast("تعذّر بدء التقاط الشاشة");
            stopSelf();
            return START_NOT_STICKY;
        }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { main.post(GuardService.this::stopSelf); }
        }, main);

        wm = getSystemService(WindowManager.class);
        setupCapture();

        worker = new HandlerThread("guard-worker");
        worker.start();
        bg = new Handler(worker.getLooper());
        running = true;
        bg.post(() -> {
            try {
                nudity = new NudityDetector(this);
            } catch (Exception e) {
                Log.e(TAG, "nudity model failed to load", e);
            }
            violence = ViolenceDetector.tryLoad(this);
            if (nudity == null && violence == null) {
                toast("تعذّر تحميل نماذج الكشف");
                main.post(this::stopSelf);
                return;
            }
            bg.post(loop);
        });
        return START_NOT_STICKY;
    }

    private void startInForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                    new NotificationChannel(CHANNEL, "الحماية", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        Notification n = b.setContentTitle("حارس الشاشة يعمل")
                .setContentText("يتم فحص ما يُعرض على الشاشة")
                .setSmallIcon(R.drawable.ic_notify)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    private void setupCapture() {
        DisplayMetrics m = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(m);
        int sw = Math.max(m.widthPixels, 1), sh = Math.max(m.heightPixels, 1);
        capW = CAPTURE_WIDTH;
        capH = Math.max(2, Math.round(sh * (CAPTURE_WIDTH / (float) sw)) / 2 * 2);
        reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
        display = projection.createVirtualDisplay("ScreenGuard", capW, capH, m.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, null);
    }

    private final Runnable loop = new Runnable() {
        @Override public void run() {
            if (!running) return;
            long next = INTERVAL_MS;
            try {
                next = tick();
            } catch (Throwable t) {
                Log.e(TAG, "tick failed", t);
            }
            if (running) bg.postDelayed(this, next);
        }
    };

    /** One step of the state machine. Returns the delay before the next step. */
    private long tick() throws Exception {
        long now = SystemClock.uptimeMillis();

        if (blocked && !peeking) {
            drain();
            if (now >= blockedUntil) {
                peeking = true;
                peekWaits = 0;
                main.post(() -> setOverlay(PEEK_ALPHA));
                drain();
                return 300; // let a dimmed frame reach the capture surface
            }
            return 200;
        }

        Image img = reader.acquireLatestImage();
        if (img == null) {
            if (peeking && ++peekWaits > 6) block(now); // no fresh frame: stay safe
            return peeking ? 100 : INTERVAL_MS;
        }
        try {
            toBitmap(img);
        } finally {
            img.close();
        }

        boolean bad = isBad(peeking ? PEEK_GAIN : 1f);
        if (peeking) {
            peeking = false;
            if (bad) block(now);
            else unblock();
        } else if (bad) {
            block(now);
        }
        return INTERVAL_MS;
    }

    private boolean isBad(float gain) throws Exception {
        int sens = Math.max(0, Math.min(2, Prefs.sensitivity(this)));
        if (nudity != null && Prefs.nudity(this)
                && nudity.score(frame, capW, capH, gain) >= NUDITY_T[sens]) return true;
        // The violence model is heavier, so on normal scans it runs on every second frame.
        if (violence == null || !Prefs.violence(this)) return false;
        if (gain == 1f && (++violenceTick % 2) != 0) return false;
        return violence.score(frame, capW, capH, gain) >= VIOLENCE_T[sens];
    }

    private int violenceTick;

    private void block(long now) {
        blocked = true;
        peeking = false;
        blockedUntil = now + Prefs.holdSeconds(this) * 1000L;
        main.post(() -> setOverlay(1f));
        setMuted(Prefs.mute(this));
    }

    private void unblock() {
        blocked = false;
        main.post(this::removeOverlay);
        setMuted(false);
    }

    private void drain() {
        Image i = reader.acquireLatestImage();
        if (i != null) i.close();
    }

    private void toBitmap(Image img) {
        Image.Plane p = img.getPlanes()[0];
        int ps = p.getPixelStride(), rs = p.getRowStride();
        int bw = rs / ps, h = img.getHeight();
        if (frame == null || frame.getWidth() != bw || frame.getHeight() != h) {
            frame = Bitmap.createBitmap(bw, h, Bitmap.Config.ARGB_8888);
        }
        ByteBuffer buf = p.getBuffer();
        buf.rewind();
        int need = bw * h * 4;
        if (buf.remaining() < need) { // last row may be shorter than the row stride
            if (padded == null || padded.capacity() < need) padded = ByteBuffer.allocateDirect(need);
            padded.clear();
            padded.put(buf);
            while (padded.position() < need) padded.put((byte) 0);
            padded.flip();
            buf = padded;
        }
        frame.copyPixelsFromBuffer(buf);
    }

    private void setMuted(boolean m) {
        if (m == muted) return;
        try {
            AudioManager am = getSystemService(AudioManager.class);
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    m ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
            muted = m;
        } catch (Exception e) {
            Log.w(TAG, "mute failed", e);
        }
    }

    // ---- overlay (main thread) ----

    private View buildOverlay() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        TextView t = new TextView(this);
        t.setText("🛡  تم حجب مشهد غير مناسب");
        t.setTextColor(0xFF9AA5B1);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        root.addView(t, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        return root;
    }

    private void setOverlay(float alpha) {
        if (!running) return;
        if (overlay == null) overlay = buildOverlay();
        overlay.setAlpha(alpha);
        if (overlayShown) return;
        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_FULLSCREEN,
                PixelFormat.TRANSLUCENT);
        try {
            wm.addView(overlay, lp);
            overlayShown = true;
        } catch (Exception e) {
            Log.e(TAG, "overlay failed (missing permission?)", e);
        }
    }

    private void removeOverlay() {
        if (!overlayShown) return;
        try { wm.removeView(overlay); } catch (Exception ignored) {}
        overlayShown = false;
    }

    private void toast(String msg) {
        main.post(() -> Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show());
    }

    @Override
    public void onDestroy() {
        running = false;
        removeOverlay();
        if (bg != null) {
            bg.removeCallbacksAndMessages(null);
            bg.post(() -> {
                setMuted(false);
                if (nudity != null) nudity.close();
                if (violence != null) violence.close();
            });
            worker.quitSafely();
        }
        if (display != null) display.release();
        if (reader != null) reader.close();
        if (projection != null) {
            MediaProjection p = projection;
            projection = null;
            try { p.stop(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }
}
