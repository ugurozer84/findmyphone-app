package com.maylo.telefonumubul;

import org.json.JSONObject;

import java.io.IOException;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** Sunucu çağrıları. Hepsi senkron; arka plan iş parçacığından çağırın. */
final class Api {

    private static final String BASE = "https://telefonumubul.maylo.tech/api";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final OkHttpClient client = new OkHttpClient();

    private Api() {}

    /** @return HTTP durum kodu */
    static int pair(String code, String name, String fcmToken) throws Exception {
        JSONObject json = new JSONObject();
        json.put("code", code);
        json.put("device_name", name == null || name.isEmpty() ? "Telefonum" : name);
        json.put("fcm_token", fcmToken);
        return post("/pair", json).code;
    }

    /** @return sunucunun bildirdiği fcm_status ("sent", "no_token", "error: ...") */
    static String trigger(String code, String fcmToken) throws Exception {
        JSONObject json = new JSONObject();
        json.put("code", code);
        // Sunucu, butonu yalnızca butonun kendisinin ya da eşleşmiş telefonun çaldırmasına izin verir.
        json.put("fcm_token", fcmToken);
        Result r = post("/trigger", json);
        if (r.code == 403) return "bu telefon butonla eşleşmiş görünmüyor; yeniden eşleştirin";
        if (r.code != 200) return "HTTP " + r.code;
        return new JSONObject(r.body).optString("fcm_status", "?");
    }

    /** Sunucudaki eşleşmeyi siler; yalnızca eşleşmiş telefonun kimliğiyle çalışır. @return HTTP durum kodu */
    static int unpair(String code, String fcmToken) throws Exception {
        JSONObject json = new JSONObject();
        json.put("code", code);
        json.put("fcm_token", fcmToken);
        return post("/unpair", json).code;
    }

    /**
     * Bu telefonla aynı ağda olan, Wi-Fi'ye bağlı ama hiçbir telefonla eşleşmemiş butonların kodları.
     * Sunucu bunu, butonun ve telefonun internete aynı adresten çıkmasından anlar.
     */
    static java.util.List<String> nearbyUnpaired() throws Exception {
        java.util.List<String> codes = new java.util.ArrayList<>();
        Request request = new Request.Builder().url(BASE + "/nearby").build();
        try (Response response = client.newCall(request).execute()) {
            if (response.code() != 200 || response.body() == null) return codes;
            org.json.JSONArray arr = new JSONObject(response.body().string()).optJSONArray("buttons");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) codes.add(arr.getJSONObject(i).getString("code"));
            }
        }
        return codes;
    }

    /** @return butonun sunucuya en son kaç saniye önce bağlandığı; hiç bağlanmadıysa -1 */
    static int buttonSeenSecsAgo(String code) throws Exception {
        Request request = new Request.Builder().url(BASE + "/device/" + code).build();
        try (Response response = client.newCall(request).execute()) {
            if (response.code() != 200 || response.body() == null) return -1;
            JSONObject json = new JSONObject(response.body().string());
            return json.isNull("hw_seen_secs_ago") ? -1 : json.getInt("hw_seen_secs_ago");
        }
    }

    /** @return butonun ev ağındaki yerel adresi; buton bildirmediyse null */
    static String buttonLocalIp(String code) throws Exception {
        Request request = new Request.Builder().url(BASE + "/device/" + code).build();
        try (Response response = client.newCall(request).execute()) {
            if (response.code() != 200 || response.body() == null) return null;
            JSONObject json = new JSONObject(response.body().string());
            return json.isNull("hw_local_ip") ? null : json.optString("hw_local_ip", null);
        }
    }

    private static Result post(String path, JSONObject json) throws IOException {
        Request request = new Request.Builder()
                .url(BASE + path)
                .post(RequestBody.create(json.toString(), JSON))
                .build();
        try (Response response = client.newCall(request).execute()) {
            return new Result(response.code(), response.body() != null ? response.body().string() : "");
        }
    }

    private static final class Result {
        final int code;
        final String body;

        Result(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }
}
