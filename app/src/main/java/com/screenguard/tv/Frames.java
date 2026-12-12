package com.screenguard.tv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Small helpers for loading models and resizing captured frames. */
final class Frames {
    private Frames() {}

    static byte[] readAsset(Context c, String name) throws IOException {
        try (InputStream in = c.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024 * 1024);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    /**
     * Copies an asset to app storage once (64 KB at a time, so it never needs much memory)
     * and returns its path. ONNX Runtime then loads the model straight from the file.
     */
    static String assetPath(Context c, String name) throws Exception {
        File f = new File(c.getFilesDir(), name);
        long installed = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).lastUpdateTime;
        if (!f.exists() || f.length() == 0 || f.lastModified() < installed) {
            File tmp = new File(c.getFilesDir(), name + ".tmp");
            try (InputStream in = c.getAssets().open(name);
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            if (f.exists()) f.delete();
            if (!tmp.renameTo(f)) throw new IOException("cannot save " + name);
        }
        return f.getAbsolutePath();
    }

    static boolean assetExists(Context c, String name) {
        try (InputStream ignored = c.getAssets().open(name)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Draws the w x h region of src into the canvas.
     * keepAspect: scales to fit and pads bottom/right with black (NudeNet style).
     * gain: brightness multiplier, used to "see through" the dimmed overlay while peeking.
     */
    static void draw(Canvas canvas, Paint paint, Bitmap src, int w, int h,
                     int dstW, int dstH, boolean keepAspect, float gain) {
        canvas.drawColor(Color.BLACK);
        if (gain != 1f) {
            paint.setColorFilter(new ColorMatrixColorFilter(new ColorMatrix(new float[]{
                    gain, 0, 0, 0, 0,
                    0, gain, 0, 0, 0,
                    0, 0, gain, 0, 0,
                    0, 0, 0, 1, 0})));
        } else {
            paint.setColorFilter(null);
        }
        RectF dst;
        if (keepAspect) {
            float s = Math.min(dstW / (float) w, dstH / (float) h);
            dst = new RectF(0, 0, w * s, h * s);
        } else {
            dst = new RectF(0, 0, dstW, dstH);
        }
        canvas.drawBitmap(src, new Rect(0, 0, w, h), dst, paint);
    }
}
