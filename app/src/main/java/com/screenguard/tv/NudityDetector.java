package com.screenguard.tv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Collections;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * Nudity detector based on the NudeNet 320n model (YOLOv8n, 18 body-part classes).
 * Output is [1, 22, 2100]: 4 box values + 18 class scores for each of 2100 anchors.
 */
final class NudityDetector implements AutoCloseable {
    static final String MODEL = "nudenet_320n.onnx";
    private static final int S = 320;

    /** BUTTOCKS_EXPOSED, FEMALE_BREAST_EXPOSED, FEMALE_GENITALIA_EXPOSED, ANUS_EXPOSED, MALE_GENITALIA_EXPOSED */
    private static final int[] EXPLICIT = {2, 3, 4, 6, 14};

    private final OrtEnvironment env;
    private final OrtSession session;
    private final String inputName;

    private final Bitmap square = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
    private final Canvas canvas = new Canvas(square);
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final int[] px = new int[S * S];
    private final FloatBuffer input = ByteBuffer.allocateDirect(3 * S * S * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();

    NudityDetector(Context c) throws Exception {
        env = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions o = new OrtSession.SessionOptions();
        o.setIntraOpNumThreads(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors())));
        session = env.createSession(Frames.readAsset(c, MODEL), o);
        inputName = session.getInputNames().iterator().next();
    }

    /** Highest confidence (0..1) of any explicit class in the frame. */
    float score(Bitmap frame, int w, int h, float gain) throws Exception {
        Frames.draw(canvas, paint, frame, w, h, S, S, true, gain);
        square.getPixels(px, 0, S, 0, 0, S, S);
        final int n = S * S;
        for (int i = 0; i < n; i++) {
            int c = px[i];
            input.put(i, ((c >> 16) & 0xFF) / 255f);
            input.put(n + i, ((c >> 8) & 0xFF) / 255f);
            input.put(2 * n + i, (c & 0xFF) / 255f);
        }
        input.rewind();
        try (OnnxTensor t = OnnxTensor.createTensor(env, input, new long[]{1, 3, S, S});
             OrtSession.Result r = session.run(Collections.singletonMap(inputName, t))) {
            float[][] out = ((float[][][]) r.get(0).getValue())[0];
            int anchors = out[0].length;
            float best = 0f;
            for (int cls : EXPLICIT) {
                float[] row = out[4 + cls];
                for (int i = 0; i < anchors; i++) if (row[i] > best) best = row[i];
            }
            return best;
        }
    }

    @Override
    public void close() {
        try { session.close(); } catch (Exception ignored) {}
    }
}
