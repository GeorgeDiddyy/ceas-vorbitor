package com.ceas.vorbitor;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.session.*;
import android.os.*;
import android.speech.tts.TextToSpeech;
import android.view.KeyEvent;
import java.util.*;

public class CeasService extends Service {
    public static boolean isRunning = false;
    public static int intervalMinutes = 60;
    public static int startEpochMinute = 0;
    public static String voiceMode = "full";
    public static float volume = 1.0f;
    public static boolean[] activeHours = new boolean[24];

    public static boolean batAlarmEnabled = true;
    public static int batTargetPercent = 95;
    private boolean batAlertTriggered = false;
    private BroadcastReceiver batteryReceiver;

    public static boolean exModeEnabled = true;
    public static int exDurationMinutes = 2;
    public static boolean exLoopEnabled = false;
    public static int exRestSeconds = 30;
    public static boolean exVoice321Enabled = true;
    public static long exEndTime = 0;
    public static String exPhase = "idle";
    public static int exSetCount = 0;

    private PowerManager.WakeLock wakeLock;
    private TextToSpeech tts;
    private MediaSession mediaSession;
    private AudioTrack silentTrack;
    private Thread audioThread;
    private volatile boolean keepAudio = false;
    private Handler handler = new Handler(Looper.getMainLooper());
    private Runnable ticker;
    private String lastTriggeredKey = "";
    private int lastSpoken321 = -1;
    private long lastToggleMs = 0;

    private static final String CHANNEL_ID = "ceas_live_silent_v8";
    private static final int NOTIF_ID = 2026;
    public static final String ACT_START = "com.ceas.vorbitor.START";
    public static final String ACT_STOP = "com.ceas.vorbitor.STOP";
    public static final String ACT_EX_TOGGLE = "com.ceas.vorbitor.EX_TOGGLE";
    public static final String ACT_REFRESH = "com.ceas.vorbitor.REFRESH";
    public static final String ACT_ALARM_WAKE = "com.ceas.vorbitor.ALARM_WAKE";

    private void speakText(String txt, float rate) {
        if (volume <= 0f || tts == null) return;
        try {
            tts.setSpeechRate(rate);
            Bundle p = new Bundle();
            p.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume);
            tts.speak(txt, TextToSpeech.QUEUE_FLUSH, p, "ceas_msg");
        } catch (Exception ignored) {}
    }

    private void playBeepTone() {
        if (volume <= 0f) return;
        try {
            ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_MUSIC, Math.round(volume * 100));
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 280);
            handler.postDelayed(tg::release, 350);
        } catch (Exception ignored) {}
    }

    private void playTripleTone() {
        playBeepTone();
        handler.postDelayed(this::playBeepTone, 450);
        handler.postDelayed(this::playBeepTone, 900);
    }
    private void handleBatteryIntent(Intent intent) {
        if (intent == null) return;
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        if (level < 0 || scale <= 0) return;
        int pct = Math.round((level * 100f) / scale);
        boolean isCharging = plugged != 0;

        if (!isCharging || pct < batTargetPercent) {
            batAlertTriggered = false;
            return;
        }
        if (batAlarmEnabled && isCharging && pct >= batTargetPercent && !batAlertTriggered) {
            batAlertTriggered = true;
            playTripleTone();
            handler.postDelayed(() -> speakText("Bateria a ajuns la " + pct + " la sută", 0.98f), 1350);
        }
    }

    private boolean isMinuteMatched(Calendar cal) {
        int m = cal.get(Calendar.MINUTE);
        if (intervalMinutes == 60) return m == 0;
        int epochMin = (int) (cal.getTimeInMillis() / 60000L);
        return ((epochMin - startEpochMinute) % intervalMinutes) == 0;
    }

    private long getNextAnnouncementMillis() {
        if (!isRunning) return 0;
        Calendar next = Calendar.getInstance();
        next.set(Calendar.MILLISECOND, 0); next.set(Calendar.SECOND, 0); next.add(Calendar.MINUTE, 1);
        for (int i = 0; i < 1445; i++) {
            int h = next.get(Calendar.HOUR_OF_DAY);
            if (activeHours[h] && isMinuteMatched(next)) return next.getTimeInMillis();
            next.add(Calendar.MINUTE, 1);
        }
        return 0;
    }

    private void scheduleExactWakeAlarm() {
        if (!isRunning) return;
        long nextMs = getNextAnnouncementMillis();
        if (nextMs <= 0) return;
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            Intent i = new Intent(this, CeasService.class).setAction(ACT_ALARM_WAKE);
            PendingIntent pi = PendingIntent.getService(this, 77, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            if (am != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextMs, pi);
                else am.setExact(AlarmManager.RTC_WAKEUP, nextMs, pi);
            }
        } catch (Exception ignored) {}
    }

    private Notification buildLiveChronoNotif() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Cronometru & Ceas Live", NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null); ch.enableVibration(false); ch.setShowBadge(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);

        long nowMs = System.currentTimeMillis();
        long nextAnnMs = getNextAnnouncementMillis();
        String nextStr = isRunning ? "Ceas activ" : "Ceas vocal oprit";
        if (nextAnnMs > nowMs) {
            Calendar c = Calendar.getInstance(); c.setTimeInMillis(nextAnnMs);
            nextStr = String.format(Locale.getDefault(), "Anunț %02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
        }

        b.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
         .setOngoing(true).setOnlyAlertOnce(true)
         .setVisibility(Notification.VISIBILITY_PUBLIC).setContentIntent(pi);

        if (exModeEnabled && !"idle".equals(exPhase) && exEndTime > nowMs) {
            String title = "work".equals(exPhase)
                ? (exLoopEnabled ? "💪 Seria " + exSetCount : "💪 Cronometru")
                : "😮‍💨 Pauză";
            b.setContentTitle(title)
             .setContentText(isRunning ? (nextStr + " • Volum: Stop") : "Volum: Stop")
             .setWhen(exEndTime).setShowWhen(true).setUsesChronometer(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) b.setChronometerCountDown(true);
        } else if (isRunning && nextAnnMs > nowMs) {
            b.setContentTitle("⏰ " + nextStr)
             .setContentText(exModeEnabled ? ("Cronometru pregătit: " + exDurationMinutes + " min (Volum: Start)") : "Ceas vorbitor activ")
             .setWhen(nextAnnMs).setShowWhen(true).setUsesChronometer(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) b.setChronometerCountDown(true);
        } else {
            b.setContentTitle("⏱️ Cronometru pregătit: " + exDurationMinutes + " min")
             .setContentText("Apasă pe Volum pentru Start / Stop")
             .setUsesChronometer(false);
        }
        return b.build();
    }
    private void updateMediaSessionState() {
        if (mediaSession == null) return;
        if (exModeEnabled) {
            mediaSession.setPlaybackToRemote(new VolumeProvider(VolumeProvider.VOLUME_CONTROL_RELATIVE, 100, 50) {
                @Override public void onAdjustVolume(int direction) {
                    if (direction != 0 && exModeEnabled) handler.post(() -> toggleExercise());
                }
            });
            mediaSession.setActive(true);
        } else {
            mediaSession.setPlaybackToLocal(new AudioAttributes.Builder().setLegacyStreamType(AudioManager.STREAM_MUSIC).build());
            mediaSession.setActive(false);
        }
    }

    private void refreshNotifNow() {
        if (!isRunning && !exModeEnabled && !batAlarmEnabled) {
            exPhase = "idle"; exEndTime = 0; exSetCount = 0;
            if (mediaSession != null) mediaSession.setActive(false);
            stopForeground(true);
            stopSelf();
            return;
        }
        if (!exModeEnabled && !"idle".equals(exPhase)) {
            exPhase = "idle"; exEndTime = 0; exSetCount = 0;
        }
        updateMediaSessionState();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildLiveChronoNotif());
    }

    public void toggleExercise() {
        if (!exModeEnabled) return;
        long now = System.currentTimeMillis();
        if (now - lastToggleMs < 450) return;
        lastToggleMs = now;

        if (!"idle".equals(exPhase)) {
            exPhase = "idle"; exEndTime = 0; exSetCount = 0; lastSpoken321 = -1;
            playBeepTone();
        } else {
            exPhase = "work"; exSetCount = 1; lastSpoken321 = -1;
            exEndTime = now + Math.max(1, exDurationMinutes) * 60000L;
            playBeepTone();
        }
        refreshNotifNow();
    }

    private void tickSecond() {
        long nowMs = System.currentTimeMillis();
        Calendar cal = Calendar.getInstance();
        int h = cal.get(Calendar.HOUR_OF_DAY), m = cal.get(Calendar.MINUTE), s = cal.get(Calendar.SECOND);

        if (batAlarmEnabled) {
            try {
                BatteryManager bm = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
                Intent batStatus = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                int plugged = batStatus != null ? batStatus.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) : 0;
                int pct = bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
                boolean isCharging = plugged != 0 || (bm != null && bm.isCharging());
                if (!isCharging || pct < batTargetPercent) {
                    batAlertTriggered = false;
                } else if (pct >= batTargetPercent && !batAlertTriggered) {
                    batAlertTriggered = true;
                    playTripleTone();
                    final int finalPct = pct;
                    handler.postDelayed(() -> speakText("Bateria a ajuns la " + finalPct + " la sută", 0.98f), 1350);
                }
            } catch (Exception ignored) {}
        }

        if (exModeEnabled && !"idle".equals(exPhase)) {
            long remMs = exEndTime - nowMs;
            if (remMs <= 0) {
                lastSpoken321 = -1;
                if ("work".equals(exPhase)) {
                    playTripleTone();
                    if (exLoopEnabled) { exPhase = "rest"; exEndTime = nowMs + exRestSeconds * 1000L; }
                    else { exPhase = "idle"; exEndTime = 0; }
                } else {
                    exPhase = "work"; exSetCount++; exEndTime = nowMs + Math.max(1, exDurationMinutes) * 60000L;
                    playTripleTone();
                }
                refreshNotifNow();
            } else {
                int totalSec = (int) Math.ceil(remMs / 1000.0);
                if (exVoice321Enabled && (totalSec == 3 || totalSec == 2 || totalSec == 1) && lastSpoken321 != totalSec) {
                    lastSpoken321 = totalSec;
                    speakText(String.valueOf(totalSec), 1.05f);
                }
            }
        }

        if (isRunning) {
            String key = h + ":" + m;
            if (s <= 8 && activeHours[h] && isMinuteMatched(cal) && !key.equals(lastTriggeredKey)) {
                lastTriggeredKey = key;
                if ("beep".equals(voiceMode)) playBeepTone();
                else {
                    String txt = "Este ora " + h;
                    if ("full".equals(voiceMode)) {
                        if (m == 0) txt += " fix";
                        else if (m == 1) txt += " și un minut";
                        else txt += " și " + m + " minute";
                    }
                    speakText(txt, 0.95f);
                }
                scheduleExactWakeAlarm();
                refreshNotifNow();
            }
        }
    }
    @Override
    public void onCreate() {
        super.onCreate();
        for (int i = 8; i <= 22; i++) activeHours[i] = true;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CeasVorbitor::ServiceLock");
            wakeLock.acquire();
        }
        tts = new TextToSpeech(this, st -> { if (st == TextToSpeech.SUCCESS) tts.setLanguage(new Locale("ro", "RO")); });

        batteryReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) { handleBatteryIntent(intent); }
        };
        Intent stickyBat = registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (stickyBat != null) handleBatteryIntent(stickyBat);

        mediaSession = new MediaSession(this, "CeasVorbitorSvcMedia");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { toggleExercise(); }
            @Override public void onPause() { toggleExercise(); }
            @Override public void onSkipToNext() {
                if (!exModeEnabled) return;
                exDurationMinutes = (exDurationMinutes >= 5) ? 1 : (exDurationMinutes + 1);
                speakText(exDurationMinutes == 1 ? "Un minut" : exDurationMinutes + " minute", 1.05f);
                refreshNotifNow();
            }
            @Override public void onSkipToPrevious() {
                if (!exModeEnabled) return;
                exDurationMinutes = (exDurationMinutes <= 1) ? 5 : (exDurationMinutes - 1);
                speakText(exDurationMinutes == 1 ? "Un minut" : exDurationMinutes + " minute", 1.05f);
                refreshNotifNow();
            }
            @Override public boolean onMediaButtonEvent(Intent i) {
                if (!exModeEnabled) return super.onMediaButtonEvent(i);
                KeyEvent ke = i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (ke != null && ke.getAction() == KeyEvent.ACTION_DOWN && ke.getRepeatCount() == 0) {
                    int c = ke.getKeyCode();
                    if (c == KeyEvent.KEYCODE_MEDIA_NEXT) { onSkipToNext(); return true; }
                    if (c == KeyEvent.KEYCODE_MEDIA_PREVIOUS) { onSkipToPrevious(); return true; }
                    if (c == KeyEvent.KEYCODE_MEDIA_PLAY || c == KeyEvent.KEYCODE_MEDIA_PAUSE || c == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || c == KeyEvent.KEYCODE_HEADSETHOOK) { toggleExercise(); return true; }
                }
                return super.onMediaButtonEvent(i);
            }
        });
        mediaSession.setPlaybackState(new PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
            .setState(PlaybackState.STATE_PLAYING, 0, 1.0f).build());
        updateMediaSessionState();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!isRunning && !exModeEnabled && !batAlarmEnabled) {
            if (mediaSession != null) mediaSession.setActive(false);
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!keepAudio) {
            keepAudio = true;
            audioThread = new Thread(() -> {
                try {
                    int sr = 8000, bs = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                    silentTrack = new AudioTrack(
                        new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
                        new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                        bs, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
                    short[] silence = new short[bs / 2]; silentTrack.play();
                    while (keepAudio) silentTrack.write(silence, 0, silence.length);
                    silentTrack.stop(); silentTrack.release();
                } catch (Exception ignored) {}
            });
            audioThread.start();

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, buildLiveChronoNotif(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, buildLiveChronoNotif());
            }
            ticker = new Runnable() { @Override public void run() { tickSecond(); handler.postDelayed(this, 1000); } };
            handler.postDelayed(ticker, 1000);
        }

        if (intent != null && intent.getAction() != null) {
            String act = intent.getAction();
            if (ACT_START.equals(act)) {
                isRunning = true;
                Calendar c = Calendar.getInstance();
                lastTriggeredKey = c.get(Calendar.HOUR_OF_DAY) + ":" + c.get(Calendar.MINUTE);
                scheduleExactWakeAlarm();
                refreshNotifNow();
            } else if (ACT_STOP.equals(act)) {
                isRunning = false;
                refreshNotifNow();
            } else if (ACT_EX_TOGGLE.equals(act)) {
                toggleExercise();
            } else if (ACT_REFRESH.equals(act)) {
                refreshNotifNow();
            } else if (ACT_ALARM_WAKE.equals(act)) {
                tickSecond();
            }
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (isRunning || batAlarmEnabled || (exModeEnabled && !"idle".equals(exPhase))) {
            Intent restart = new Intent(getApplicationContext(), CeasService.class);
            PendingIntent pi = PendingIntent.getService(this, 1, restart, PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE);
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 500, pi);
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        keepAudio = false;
        handler.removeCallbacks(ticker);
        try { if (batteryReceiver != null) unregisterReceiver(batteryReceiver); } catch (Exception ignored) {}
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (tts != null) { tts.stop(); tts.shutdown(); }
        if (mediaSession != null) { mediaSession.setActive(false); mediaSession.release(); }
        super.onDestroy();
    }
                                                     }
                
