package com.gypopo.dialer;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Связь с админкой HR-портала: «номер из анкеты → набор на этом телефоне».
 * Телефон привязывается к учётной записи админки (у пользователя один телефон).
 *
 * Привязка: QR в профиле админки или у номера → страница портала → jhtdialer://pair?code=…&host=…
 * → сюда. Отправляем код, токен Firebase и имя телефона, получаем ключ
 * устройства (jhd_…). Ключ хранится в приватных настройках приложения и
 * не попадает в WebView.
 *
 * Номер приходит не в пуше: пуш несёт только id запроса, номер забираем
 * по ключу (см. DialerPushService). Работаем только с хостами из
 * res/values/pc_link.xml и только по HTTPS.
 */
final class PcLink {

    static final String TAG = "PcLink";
    static final String SCHEME = "jhtdialer";

    private static final String PREFS = "pc_link";
    private static final String KEY_HOST = "host";
    private static final String KEY_TOKEN = "device_token";
    private static final int TIMEOUT_MS = 8000;

    private static final ExecutorService IO = Executors.newSingleThreadExecutor();

    private PcLink() {}

    // ---------- привязка ----------

    static boolean isPairUri(Uri uri) {
        return uri != null && SCHEME.equalsIgnoreCase(uri.getScheme()) && "pair".equalsIgnoreCase(uri.getHost());
    }

    static void startPairing(Context context, Uri uri) {
        final Context app = context.getApplicationContext();
        final String code = uri.getQueryParameter("code");
        final String host = normalizeHost(uri.getQueryParameter("host"));

        if (code == null || !code.matches("[A-Za-z0-9]{8}")) {
            toast(app, "Код привязки повреждён. Отсканируйте QR ещё раз.");
            return;
        }
        if (!isAllowedHost(app, host)) {
            toast(app, "Этот сайт не разрешён для привязки: " + host);
            return;
        }

        toast(app, "Привязываем телефон…");
        try {
            FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
                if (!task.isSuccessful() || task.getResult() == null) {
                    Log.w(TAG, "FCM token failed", task.getException());
                    toast(app, "Нет связи с Firebase. Проверьте интернет и повторите.");
                    return;
                }
                final String fcmToken = task.getResult();
                IO.execute(() -> pair(app, host, code, fcmToken));
            });
        } catch (Exception e) {
            // В сборке нет google-services.json: Firebase не инициализирован.
            Log.w(TAG, "Firebase not configured", e);
            toast(app, "Эта сборка Звонилки без Firebase: номера с компьютера приходить не будут.");
        }
    }

    private static void pair(Context app, String host, String code, String fcmToken) {
        try {
            JSONObject body = new JSONObject();
            body.put("code", code);
            body.put("device_name", deviceName(app));
            body.put("fcm_token", fcmToken);
            body.put("app_version", appVersion(app));

            // Тот же сайт — переиспользуем ключ: повторная привязка или переход к другой учётной записи.
            String token = host.equals(prefs(app).getString(KEY_HOST, null)) ? prefs(app).getString(KEY_TOKEN, null) : null;

            Response r = request("POST", "https://" + host + "/api/dialer/v1/pair", token, body);
            if (r.code == 401 && token != null) {
                // Телефон отключили в админке — привязываемся заново, с новым ключом.
                r = request("POST", "https://" + host + "/api/dialer/v1/pair", null, body);
            }
            if (r.code != 200) {
                toast(app, r.message("Не удалось привязать телефон (" + r.code + ")."));
                return;
            }

            JSONObject json = new JSONObject(r.body);
            String newToken = json.optString("device_token", "");
            SharedPreferences.Editor e = prefs(app).edit().putString(KEY_HOST, host);
            if (!newToken.isEmpty()) e.putString(KEY_TOKEN, newToken);
            e.apply();

            String account = json.optString("account", "");
            toast(app, account.isEmpty() ? "Готово: телефон привязан к админке." : "Готово: телефон привязан к учётной записи «" + account + "».");
        } catch (Exception ex) {
            Log.w(TAG, "pair failed", ex);
            toast(app, "Нет связи с " + host + ". Проверьте интернет и повторите.");
        }
    }

    // ---------- токен Firebase сменился ----------

    static void onNewFcmToken(Context context, String fcmToken) {
        final Context app = context.getApplicationContext();
        final String host = prefs(app).getString(KEY_HOST, null);
        final String token = prefs(app).getString(KEY_TOKEN, null);
        if (host == null || token == null) return;

        IO.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("fcm_token", fcmToken);
                Response r = request("POST", "https://" + host + "/api/dialer/v1/fcm-token", token, body);
                if (r.code == 401) forget(app);
            } catch (Exception e) {
                Log.w(TAG, "fcm-token update failed", e);
            }
        });
    }

    // ---------- номер по запросу из пуша (вызывается в потоке FCM) ----------

    /** {number, name, job} или null: запрос чужой, просрочен или сайт не тот. */
    static JSONObject fetchRequest(Context context, String host, String rid) {
        Context app = context.getApplicationContext();
        String savedHost = prefs(app).getString(KEY_HOST, null);
        String token = prefs(app).getString(KEY_TOKEN, null);
        host = normalizeHost(host);

        if (token == null || savedHost == null || !savedHost.equals(host) || rid == null
                || !rid.matches("[0-9a-fA-F-]{36}")) {
            return null;
        }
        try {
            Response r = request("GET", "https://" + host + "/api/dialer/v1/requests/" + rid, token, null);
            if (r.code == 401) forget(app);
            if (r.code != 200) return null;
            JSONObject json = new JSONObject(r.body);
            String number = json.optString("number", "");
            return number.matches("\\+?[0-9]{3,20}") ? json : null;
        } catch (Exception e) {
            Log.w(TAG, "fetch request failed", e);
            return null;
        }
    }

    // ---------- вспомогательное ----------

    private static void forget(Context app) {
        prefs(app).edit().remove(KEY_TOKEN).apply();
    }

    private static SharedPreferences prefs(Context app) {
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String normalizeHost(String host) {
        return host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isAllowedHost(Context app, String host) {
        if (host.isEmpty()) return false;
        String[] allowed = app.getResources().getStringArray(R.array.pc_link_hosts);
        return Arrays.asList(allowed).contains(host);
    }

    private static String deviceName(Context app) {
        try {
            String name = Settings.Global.getString(app.getContentResolver(), "device_name");
            if (name != null && !name.trim().isEmpty()) return trim(name.trim());
        } catch (Exception ignored) {
        }
        String model = Build.MODEL == null ? "" : Build.MODEL;
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER;
        if (!maker.isEmpty() && !model.toLowerCase(Locale.ROOT).startsWith(maker.toLowerCase(Locale.ROOT))) {
            model = Character.toUpperCase(maker.charAt(0)) + maker.substring(1) + " " + model;
        }
        return model.isEmpty() ? "Телефон" : trim(model);
    }

    private static String appVersion(Context app) {
        try {
            return app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    private static String trim(String s) {
        return s.length() > 100 ? s.substring(0, 100) : s;
    }

    private static void toast(Context app, String text) {
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(app, text, Toast.LENGTH_LONG).show());
    }

    private static final class Response {
        final int code;
        final String body;

        Response(int code, String body) {
            this.code = code;
            this.body = body;
        }

        String message(String fallback) {
            try {
                String m = new JSONObject(body).optString("message", "");
                return m.isEmpty() ? fallback : m;
            } catch (Exception e) {
                return fallback;
            }
        }
    }

    private static Response request(String method, String url, String bearer, JSONObject body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("Accept", "application/json");
            if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream os = c.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            return new Response(code, read(in));
        } finally {
            c.disconnect();
        }
    }

    private static String read(InputStream in) throws Exception {
        if (in == null) return "";
        try (InputStream is = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            int total = 0;
            while ((n = is.read(buf)) != -1 && total < 64 * 1024) {
                out.write(buf, 0, n);
                total += n;
            }
            return out.toString("UTF-8");
        }
    }
}
