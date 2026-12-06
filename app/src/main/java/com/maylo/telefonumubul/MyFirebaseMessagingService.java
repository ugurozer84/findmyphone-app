package com.maylo.telefonumubul;

import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.annotation.NonNull;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

public class MyFirebaseMessagingService extends FirebaseMessagingService {

    private static final String TAG = "FCM";

    @Override
    public void onMessageReceived(@NonNull RemoteMessage remoteMessage) {
        Log.d(TAG, "Mesaj alındı. Data: " + remoteMessage.getData());

        try {
            AlarmService.start(this);
        } catch (Exception e) {
            // Ön plan servisi başlatılamadıysa en azından tam ekran bildirimi göster.
            Log.e(TAG, "AlarmService başlatılamadı", e);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(AlarmService.NOTIFICATION_ID, AlarmService.buildNotification(this));
        }
    }

    @Override
    public void onNewToken(@NonNull String token) {
        // Token yenilenirse sunucudaki eşleşme eskir; kayıtlı kodla yeniden eşleştir.
        SharedPreferences prefs = getSharedPreferences("tb_prefs", Context.MODE_PRIVATE);
        String code = prefs.getString("device_code", "");
        if (code.isEmpty()) return;
        String name = prefs.getString("device_name", "Telefonum");
        try {
            Api.pair(code, name, token);
        } catch (Exception e) {
            Log.e(TAG, "Token yenileme sunucuya iletilemedi", e);
        }
    }
}
