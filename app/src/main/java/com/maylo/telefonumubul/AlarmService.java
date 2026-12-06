package com.maylo.telefonumubul;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

/**
 * Alarmı çalan ön plan servisi. Ses, FCM servisi yerine burada çalınır; böylece
 * uygulama arka planda ya da kapalıyken sistem sesi kesmez.
 */
public class AlarmService extends Service {

    public static final String ACTION_START = "com.maylo.telefonumubul.ALARM_START";
    public static final String ACTION_STOP = "com.maylo.telefonumubul.ALARM_STOP";
    public static final String ACTION_STOPPED = "com.maylo.telefonumubul.ALARM_STOPPED";
    public static final String CHANNEL_ID = "phone_finder_alarm_v2";
    public static final int NOTIFICATION_ID = 1001;

    private static final String TAG = "AlarmService";
    private static final long MAX_RING_MS = 2 * 60 * 1000;

    public static volatile boolean isRunning = false;

    private MediaPlayer mediaPlayer;
    private Vibrator vibrator;
    private PowerManager.WakeLock wakeLock;
    private int previousAlarmVolume = -1;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable autoStop = this::stopSelf;

    public static void start(Context context) {
        Intent i = new Intent(context, AlarmService.class).setAction(ACTION_START);
        ContextCompat.startForegroundService(context, i);
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, AlarmService.class));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }

        Notification notification = buildNotification(this);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception e) {
            Log.e(TAG, "startForeground başarısız", e);
        }

        if (!isRunning) {
            isRunning = true;
            acquireWakeLock();
            startSound();
            startVibration();
        }

        handler.removeCallbacks(autoStop);
        handler.postDelayed(autoStop, MAX_RING_MS);

        // Ekran açıkken tam ekran bildirim yalnızca üstten bant olarak görünür;
        // "diğer uygulamaların üzerinde göster" izni varsa ekranı doğrudan aç.
        try {
            startActivity(alarmActivityIntent(this));
        } catch (Exception e) {
            Log.w(TAG, "AlarmActivity doğrudan açılamadı: " + e.getMessage());
        }

        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        handler.removeCallbacksAndMessages(null);

        if (mediaPlayer != null) {
            try {
                mediaPlayer.stop();
            } catch (Exception ignored) {}
            mediaPlayer.release();
            mediaPlayer = null;
        }
        if (vibrator != null) {
            vibrator.cancel();
        }
        if (previousAlarmVolume >= 0) {
            try {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                am.setStreamVolume(AudioManager.STREAM_ALARM, previousAlarmVolume, 0);
            } catch (Exception ignored) {}
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }

        sendBroadcast(new Intent(ACTION_STOPPED).setPackage(getPackageName()));
        super.onDestroy();
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TelefonumuBul:Alarm");
            wakeLock.acquire(MAX_RING_MS);
        } catch (Exception e) {
            Log.w(TAG, "WakeLock alınamadı", e);
        }
        // Ekranı hemen uyandırırsak sistem tam ekran bildirimi yerine üstten bant gösterir.
        // Önce tam ekran bildirimine fırsat ver; alarm ekranı açılmadıysa ekranı elle uyandır.
        handler.postDelayed(this::wakeScreenIfNeeded, 2500);
    }

    private void wakeScreenIfNeeded() {
        if (!isRunning || AlarmActivity.isVisible) return;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm.isInteractive()) return;
            PowerManager.WakeLock screenLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "TelefonumuBul:AlarmScreen");
            screenLock.acquire(30000);
        } catch (Exception e) {
            Log.w(TAG, "Ekran uyandırılamadı", e);
        }
    }

    private void startSound() {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            previousAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM);
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
        } catch (Exception e) {
            Log.w(TAG, "Ses seviyesi ayarlanamadı", e);
        }

        int[] types = {RingtoneManager.TYPE_RINGTONE, RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_NOTIFICATION};
        for (int type : types) {
            Uri uri = RingtoneManager.getDefaultUri(type);
            if (uri == null) continue;
            MediaPlayer mp = new MediaPlayer();
            try {
                mp.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
                mp.setDataSource(this, uri);
                mp.setLooping(true);
                mp.prepare();
                mp.start();
                mediaPlayer = mp;
                return;
            } catch (Exception e) {
                Log.w(TAG, "Ses çalınamadı (tür " + type + ")", e);
                mp.release();
            }
        }
    }

    private void startVibration() {
        try {
            vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (vibrator == null) return;
            long[] pattern = {0, 800, 400};
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .build();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0), attrs);
            } else {
                vibrator.vibrate(pattern, 0, attrs);
            }
        } catch (Exception e) {
            Log.w(TAG, "Titreşim başlatılamadı", e);
        }
    }

    static Intent alarmActivityIntent(Context context) {
        return new Intent(context, AlarmActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    static void ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Telefon bulma alarmı", NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("Butona basıldığında telefonu çaldıran alarm");
        channel.setSound(null, null); // sesi servis çalıyor
        channel.enableVibration(false);
        channel.setBypassDnd(true);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(channel);
    }

    static Notification buildNotification(Context context) {
        ensureChannel(context);
        int immutable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0;

        PendingIntent openAlarm = PendingIntent.getActivity(
                context, 0, alarmActivityIntent(context), PendingIntent.FLAG_UPDATE_CURRENT | immutable);
        PendingIntent stopAlarm = PendingIntent.getService(
                context, 1, new Intent(context, AlarmService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | immutable);

        return new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_dialer)
                .setContentTitle("🔔 Buradayım! Telefonun çalıyor")
                .setContentText("Susturmak için dokun")
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(openAlarm)
                .setFullScreenIntent(openAlarm, true)
                .addAction(0, "Sustur", stopAlarm)
                .setOngoing(true)
                .build();
    }
}
