package com.gypopo.dialer;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import org.json.JSONObject;

import java.util.Map;

/**
 * Пуш «набрать номер» из админки HR-портала.
 *
 * Пуш несёт только id запроса: номер и имя забираем с сервера по ключу
 * устройства (PcLink.fetchRequest). Дальше:
 *  - разрешено «Поверх других окон», экран включён и разблокирован — сразу
 *    открываем набор с номером;
 *  - иначе уведомление: тап открывает набор с номером.
 * Звонок сам не начинается никогда: вызов нажимает человек.
 */
public class DialerPushService extends FirebaseMessagingService {

    static final String CHANNEL = "pc_calls";
    private static final long NOTIFICATION_TIMEOUT_MS = 2 * 60 * 1000;

    @Override
    public void onNewToken(@NonNull String token) {
        PcLink.onNewFcmToken(this, token);
    }

    @Override
    public void onMessageReceived(@NonNull RemoteMessage message) {
        Map<String, String> data = message.getData();
        if (!"dial".equals(data.get("type"))) return;

        // onMessageReceived уже в фоновом потоке, сетевой запрос здесь допустим (~10 с).
        JSONObject req = PcLink.fetchRequest(this, data.get("host"), data.get("rid"));
        if (req == null) return;

        String number = req.optString("number");
        String name = req.optString("name", "");
        String job = req.optString("job", "");

        if (canOpenDirectly()) {
            try {
                startActivity(dialIntent(number).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            } catch (Exception e) {
                Log.w(PcLink.TAG, "direct open failed, falling back to notification", e);
            }
        }
        notify(number, name, job);
    }

    private Intent dialIntent(String number) {
        return new Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null), this, MainActivity.class);
    }

    /** Открыть набор без тапа можно только с разрешением «Поверх других окон» и на разблокированном экране. */
    private boolean canOpenDirectly() {
        if (DialerInCallService.hasLiveCall()) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) return false;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return pm != null && pm.isInteractive() && km != null && !km.isKeyguardLocked();
    }

    private void notify(String number, String name, String job) {
        createChannel();

        PendingIntent open = PendingIntent.getActivity(this, number.hashCode(),
            dialIntent(number).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String title = name.isEmpty() ? number : name;
        String text = name.isEmpty() ? (job.isEmpty() ? "Номер с компьютера" : job) : number + (job.isEmpty() ? "" : " · " + job);

        // На заблокированном экране — без имени и номера.
        Notification publicVersion = new NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentTitle("Номер с компьютера")
            .setContentText("Разблокируйте, чтобы набрать")
            .build();

        Notification n = new NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText("с компьютера")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(open)
            .addAction(android.R.drawable.sym_action_call, "Набрать", open)
            .setAutoCancel(true)
            .setTimeoutAfter(NOTIFICATION_TIMEOUT_MS)
            .build();

        try {
            NotificationManagerCompat.from(this).notify(CHANNEL, number.hashCode(), n);
        } catch (SecurityException e) {
            // Android 13+: уведомления запрещены пользователем.
            Log.w(PcLink.TAG, "notifications not allowed", e);
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Номера с компьютера", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("Номер, отправленный из админки на этот телефон");
        ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        nm.createNotificationChannel(ch);
    }
}
