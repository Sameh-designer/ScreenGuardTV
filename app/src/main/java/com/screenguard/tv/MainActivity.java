package com.screenguard.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 1;
    private static final String[] SENS = {"منخفضة", "متوسطة", "عالية"};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView status;
    private Button btnToggle, btnNudity, btnViolence, btnSens, btnHold, btnMute, btnPin, btnDebug;
    private boolean violenceModel;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        status = findViewById(R.id.status);
        btnToggle = findViewById(R.id.btnToggle);
        btnNudity = findViewById(R.id.btnNudity);
        btnViolence = findViewById(R.id.btnViolence);
        btnSens = findViewById(R.id.btnSens);
        btnHold = findViewById(R.id.btnHold);
        btnMute = findViewById(R.id.btnMute);
        btnPin = findViewById(R.id.btnPin);
        btnDebug = findViewById(R.id.btnDebug);
        violenceModel = Frames.assetExists(this, ViolenceDetector.MODEL);

        ((TextView) findViewById(R.id.help)).setText(
                "• يعمل مع يوتيوب وتطبيقات IPTV وأي تطبيق لا يمنع تصوير الشاشة.\n"
                + "• المنصات المحمية (مثل Netflix وShahid) تظهر سوداء للتطبيق فلا يمكن فحصها.\n"
                + "• قد يمر جزء من الثانية من المشهد قبل الحجب، وقد يُحجب مشهد سليم أحياناً.\n"
                + "• ضع رمزاً سرياً حتى لا يتمكن الأطفال من إيقاف الحماية أو تغيير الإعدادات.");

        btnToggle.setOnClickListener(v -> {
            if (GuardService.running) {
                requirePin(() -> {
                    stopService(new Intent(this, GuardService.class));
                    handler.postDelayed(this::refresh, 300);
                });
            } else {
                startProtection();
            }
        });
        btnNudity.setOnClickListener(v -> requirePin(() -> {
            Prefs.putBool(this, "nudity", !Prefs.nudity(this));
            refresh();
        }));
        btnViolence.setOnClickListener(v -> {
            if (!violenceModel) {
                info("نموذج كشف العنف غير مضاف",
                        "لا يوجد ملف violence.onnx داخل التطبيق.\n"
                        + "أضف نموذج تصنيف عنف بصيغة ONNX باسم violence.onnx في مجلد "
                        + "app/src/main/assets ثم أعد بناء التطبيق (التفاصيل في ملف README).");
                return;
            }
            requirePin(() -> {
                Prefs.putBool(this, "violence", !Prefs.violence(this));
                refresh();
            });
        });
        btnSens.setOnClickListener(v -> requirePin(() -> {
            Prefs.putInt(this, "sens", (Prefs.sensitivity(this) + 1) % 3);
            refresh();
        }));
        btnHold.setOnClickListener(v -> requirePin(() -> {
            int cur = Prefs.holdSeconds(this), idx = 0;
            for (int i = 0; i < Prefs.HOLD_CHOICES.length; i++) if (Prefs.HOLD_CHOICES[i] == cur) idx = i;
            Prefs.putInt(this, "hold", Prefs.HOLD_CHOICES[(idx + 1) % Prefs.HOLD_CHOICES.length]);
            refresh();
        }));
        btnMute.setOnClickListener(v -> requirePin(() -> {
            Prefs.putBool(this, "mute", !Prefs.mute(this));
            refresh();
        }));
        btnPin.setOnClickListener(v -> requirePin(this::setPinDialog));
        btnDebug.setOnClickListener(v -> requirePin(() -> {
            Prefs.putBool(this, "debug", !Prefs.debug(this));
            refresh();
        }));

        btnToggle.requestFocus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        boolean on = GuardService.running;
        if (!on && Prefs.active(this)) {
            // The service was running but its process died without a clean stop.
            Prefs.setActive(this, false);
            if (Prefs.lastError(this).isEmpty()) {
                String st = Prefs.stage(this);
                Prefs.setError(this, "توقف التطبيق فجأة"
                        + (st.isEmpty() ? "" : " أثناء: " + st));
            }
        }
        String err = Prefs.lastError(this);
        status.setText(on ? "✅ الحماية تعمل الآن"
                : "⛔ الحماية متوقفة" + (err.isEmpty() ? "" : "\nسبب التوقف: " + err));
        btnToggle.setText(on ? "إيقاف الحماية" : "▶ تشغيل الحماية");
        btnNudity.setText("حجب المشاهد الإباحية: " + (Prefs.nudity(this) ? "مفعّل" : "معطّل"));
        btnViolence.setText("حجب مشاهد العنف: " + (!violenceModel ? "غير متوفر (يحتاج نموذج)"
                : Prefs.violence(this) ? "مفعّل" : "معطّل"));
        btnSens.setText("الحساسية: " + SENS[Math.max(0, Math.min(2, Prefs.sensitivity(this)))]);
        btnHold.setText("مدة الحجب قبل إعادة الفحص: " + Prefs.holdSeconds(this) + " ثوانٍ");
        btnMute.setText("كتم الصوت أثناء الحجب: " + (Prefs.mute(this) ? "نعم" : "لا"));
        btnPin.setText(Prefs.hasPin(this) ? "تغيير / إزالة الرمز السري" : "تعيين رمز سري (PIN)");
        btnDebug.setText("وضع الاختبار (عرض الأرقام على الشاشة): " + (Prefs.debug(this) ? "مفعّل" : "معطّل"));
    }

    // ---- start flow ----

    private void startProtection() {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            askOverlayPermission();
            return;
        }
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        } catch (ActivityNotFoundException e) {
            info("الجهاز لا يدعم التقاط الشاشة",
                    "نظام هذا الجهاز لا يحتوي على نافذة إذن تصوير الشاشة، لذلك لا يمكن تشغيل الحماية عليه.");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "لم يتم منح إذن التقاط الشاشة", Toast.LENGTH_LONG).show();
            return;
        }
        Intent s = new Intent(this, GuardService.class)
                .putExtra(GuardService.EXTRA_CODE, resultCode)
                .putExtra(GuardService.EXTRA_DATA, data);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(s);
        else startService(s);
        Toast.makeText(this, "تم تشغيل الحماية — يمكنك فتح يوتيوب أو IPTV الآن", Toast.LENGTH_LONG).show();
        handler.postDelayed(() -> {
            refresh();
            moveTaskToBack(true);
        }, 800);
    }

    private void askOverlayPermission() {
        new AlertDialog.Builder(this)
                .setTitle("مطلوب إذن العرض فوق التطبيقات")
                .setMessage("يحتاج التطبيق هذا الإذن ليغطي المشاهد غير المناسبة فوق يوتيوب وIPTV.")
                .setPositiveButton("فتح الإعدادات", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + getPackageName())));
                    } catch (ActivityNotFoundException e) {
                        info("الإعداد غير موجود في هذا الجهاز",
                                "بعض أجهزة التلفاز تخفي هذا الإعداد. يمكن منحه من الكمبيوتر بأمر ADB:\n\n"
                                + "adb shell appops set " + getPackageName() + " SYSTEM_ALERT_WINDOW allow");
                    }
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    // ---- PIN ----

    private void requirePin(Runnable action) {
        if (!Prefs.hasPin(this)) {
            action.run();
            return;
        }
        EditText e = pinField();
        new AlertDialog.Builder(this)
                .setTitle("أدخل الرمز السري")
                .setView(e)
                .setPositiveButton("تأكيد", (d, w) -> {
                    if (Prefs.checkPin(this, e.getText().toString())) action.run();
                    else Toast.makeText(this, "رمز خاطئ", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private void setPinDialog() {
        EditText e = pinField();
        e.setHint("اتركه فارغاً لإزالة الرمز");
        new AlertDialog.Builder(this)
                .setTitle("الرمز السري الجديد (4 أرقام أو أكثر)")
                .setView(e)
                .setPositiveButton("حفظ", (d, w) -> {
                    String pin = e.getText().toString().trim();
                    if (!pin.isEmpty() && pin.length() < 4) {
                        Toast.makeText(this, "الرمز قصير جداً", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    Prefs.setPin(this, pin);
                    Toast.makeText(this, pin.isEmpty() ? "تمت إزالة الرمز" : "تم حفظ الرمز",
                            Toast.LENGTH_SHORT).show();
                    refresh();
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private EditText pinField() {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        e.setPadding(pad, pad / 2, pad, pad / 2);
        return e;
    }

    private void info(String title, String msg) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(msg)
                .setPositiveButton("حسناً", null).show();
    }
}
