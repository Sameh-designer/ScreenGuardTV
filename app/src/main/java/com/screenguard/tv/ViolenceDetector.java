package com.screenguard.tv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Collections;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

/**
 * Optional violence classifier, loaded from assets/violence.onnx if present.
 * Expected: image input [1,3,H,W] (ImageNet normalisation), output [1,1] (violence probability
 * or logit) or [1,2] (index 1 = violence, probabilities or logits).
 */
final class ViolenceDetector implements AutoCloseable {
    static final String MODEL = "violence.onnx";
    private static final float[] MEAN = {0.485f, 0.456f, 0.406f};
    private static final float[] STD = {0.229f, 0.224f, 0.225f};

    private final OrtEnvironment env;
    private final OrtSession session;
    private final String inputName;
    private final int size;
    private final Bitmap img;
    private final Canvas canvas;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final int[] px;
    private final FloatBuffer input;

    static ViolenceDetector tryLoad(Context c) {
        if (!Frames.assetExists(c, MODEL)) return null;
        try {
            return new ViolenceDetector(c);
        } catch (Throwable e) {
            android.util.Log.e("ScreenGuard", "violence model failed to load", e);
            return null;
        }
    }

    private ViolenceDetector(Context c) throws Exception {
        env = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions o = new OrtSession.SessionOptions();
        o.setIntraOpNumThreads(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors())));
        session = env.createSession(Frames.assetPath(c, MODEL), o);
        inputName = session.getInputNames().iterator().next();
        int s = 224;
        NodeInfo ni = session.getInputInfo().get(inputName);
        if (ni != null && ni.getInfo() instanceof TensorInfo) {
            long[] shape = ((TensorInfo) ni.getInfo()).getShape();
            if (shape.length == 4 && shape[2] > 0) s = (int) shape[2];
        }
        size = s;
        img = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        canvas = new Canvas(img);
        px = new int[size * size];
        input = ByteBuffer.allocateDirect(3 * size * size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    float score(Bitmap frame, int w, int h, float gain) throws Exception {
        Frames.draw(canvas, paint, frame, w, h, size, size, false, gain);
        img.getPixels(px, 0, size, 0, 0, size, size);
        final int n = size * size;
        for (int i = 0; i < n; i++) {
            int c = px[i];
            input.put(i, (((c >> 16) & 0xFF) / 255f - MEAN[0]) / STD[0]);
            input.put(n + i, (((c >> 8) & 0xFF) / 255f - MEAN[1]) / STD[1]);
            input.put(2 * n + i, ((c & 0xFF) / 255f - MEAN[2]) / STD[2]);
        }
        input.rewind();
        try (OnnxTensor t = OnnxTensor.createTensor(env, input, new long[]{1, 3, size, size});
             OrtSession.Result r = session.run(Collections.singletonMap(inputName, t))) {
            Object v = r.get(0).getValue();
            float[] o;
            if (v instanceof float[][]) o = ((float[][]) v)[0];
            else if (v instanceof float[]) o = (float[]) v;
            else return 0f;
            if (o.length == 1) {
                float p = o[0];
                return (p < 0f || p > 1f) ? sigmoid(p) : p;
            }
            float sum = 0f;
            boolean probs = true;
            for (float x : o) { sum += x; if (x < 0f) probs = false; }
            if (probs && Math.abs(sum - 1f) < 0.02f) return o[1];
            // logits -> softmax probability of class 1
            float max = Float.NEGATIVE_INFINITY;
            for (float x : o) max = Math.max(max, x);
            float den = 0f;
            for (float x : o) den += (float) Math.exp(x - max);
            return (float) Math.exp(o[1] - max) / den;
        }
    }

    private static float sigmoid(float x) { return 1f / (1f + (float) Math.exp(-x)); }

    @Override
    public void close() {
        try { session.close(); } catch (Exception ignored) {}
    }
}
