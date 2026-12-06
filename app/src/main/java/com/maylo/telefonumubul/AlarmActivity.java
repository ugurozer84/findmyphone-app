package com.maylo.telefonumubul;

import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;

import androidx.appcompat.app.AppCompatActivity;

public class AlarmActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null) {
                km.requestDismissKeyguard(this, null);
            }
        } else {
            getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED |
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD |
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON |
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            );
        }

        setContentView(R.layout.activity_alarm);

        Button btnStop = findViewById(R.id.btnStop);
        btnStop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopAlarmAndDismiss();
                finish();
            }
        });
    }

    private void stopAlarmAndDismiss() {
        if (MyFirebaseMessagingService.mediaPlayer != null) {
            try {
                if (MyFirebaseMessagingService.mediaPlayer.isPlaying()) {
                    MyFirebaseMessagingService.mediaPlayer.stop();
                }
                MyFirebaseMessagingService.mediaPlayer.release();
            } catch (Exception ignored) {}
            MyFirebaseMessagingService.mediaPlayer = null;
        }

        if (MyFirebaseMessagingService.vibrator != null) {
            try {
                MyFirebaseMessagingService.vibrator.cancel();
            } catch (Exception ignored) {}
            MyFirebaseMessagingService.vibrator = null;
        }

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(1001);
        }
    }

    @Override
    protected void onDestroy() {
        stopAlarmAndDismiss();
        super.onDestroy();
    }
}
