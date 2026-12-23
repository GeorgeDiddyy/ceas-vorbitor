package com.ceas.vorbitor;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.session.*;
import android.net.Uri;
import android.os.*;
import android.speech.tts.TextToSpeech;
import android.view.KeyEvent;
import java.io.File;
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
    public static String batChargeListCsv = "80,85,90,95";
    public static String batSoundType = "triple_beep";
    public static String batCustomText = "Bateria e la {pct}%";
    public static String batCustomAudioPath = "";
    public static boolean lowBatAlarmEnabled = false;
    public static int lowBatTargetPercent = 20;
    public static String batDischargeListCsv = "20,15,10";

    private final Set<Integer> triggeredChargePcts = new HashSet<>();
    private final Set<Integer> triggeredDischargePcts = new HashSet<>();
    private BroadcastReceiver batteryReceiver;
    private MediaPlayer customMediaPlayer;

    public static boolean exModeEnabled = true;
    public static int exDurationMinutes = 5;
    public static int exDurationMinutes2 = 3;
    public static boolean exVoiceDurationEnabled = true;
    public static int activeExMinutes = 5;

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
    private long lastSpeakTimeMs = 0;
    private boolean ttsReady = false;

    private static final String CHANNEL_ID = "ceas_live_silent_v9";
    private static final int NOTIF_ID = 2026;
    public static final String ACT_START = "com.ceas.vorbitor.START";
    public static final String ACT_STOP = "com.ceas.vorbitor.STOP";
    public static final String ACT_EX_TOGGLE = "com.ceas.vorbitor.EX_TOGGLE";
    public static final String ACT_SPEAK_TIME = "com.ceas.vorbitor.SPEAK_TIME";
    public static final String ACT_REFRESH = "com.ceas.vorbitor.REFRESH";
    public static final String ACT_ALARM_WAKE = "com.ceas.vorbitor.ALARM_WAKE";
    public static final String ACT_TEST_BAT = "com.ceas.vorbitor.TEST_BAT";
        private void initTtsIfNeeded(Runnable onReady) {
        if (tts != null && ttsReady) {
            if (onReady != null) onReady.run();
            return;
        }
        try { if (tts != null) { tts.stop(); tts.shutdown(); } } catch (Exception ignored) {}
        ttsReady = false;
        tts = new TextToSpeech(getApplicationContext(), st -> {
            if (st == TextToSpeech.SUCCESS) {
                tts.setLanguage(new Locale("ro", "RO"));
                tts.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
                ttsReady = true;
                if (onReady != null) onReady.run();
            }
        });
    }

    private void speakText(String txt, float rate) {
        if (volume <= 0f || txt == null || txt.trim().isEmpty()) return;
        initTtsIfNeeded(() -> {
            try {
                tts.setSpeechRate(rate);
                Bundle p = new Bundle();
                p.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume);
                int res = tts.speak(txt, TextToSpeech.QUEUE_FLUSH, p, "ceas_msg_" + System.currentTimeMillis());
                if (res == TextToSpeech.ERROR) {
                    ttsReady = false;
                    initTtsIfNeeded(() -> {
                        try {
                            tts.setSpeechRate(rate);
                            tts.speak(txt, TextToSpeech.QUEUE_FLUSH, p, "ceas_retry");
                        } catch (Exception ignored) {}
                    });
                }
            } catch (Exception ignored) { ttsReady = false; }
        });
    }

    private void vibrateShort(int ms) {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
                else v.vibrate(ms);
            }
        } catch (Exception ignored) {}
    }

    private void vibrateDouble() {
        vibrateShort(180);
        handler.postDelayed(() -> vibrateShort(220), 280);
    }

    private void playToneCode(int toneCode, int durMs) {
        if (volume <= 0f) return;
        try {
            ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_MUSIC, Math.round(volume * 100));
            tg.startTone(toneCode, durMs);
            handler.postDelayed(tg::release, durMs + 80);
        } catch (Exception ignored) {}
    }

    private void playBeepTone() { playToneCode(ToneGenerator.TONE_PROP_BEEP, 280); }

    private void playChronoStartSound() {
        playToneCode(ToneGenerator.TONE_PROP_BEEP2, 160);
        handler.postDelayed(() -> playToneCode(ToneGenerator.TONE_PROP_ACK, 240), 200);
    }

    private void playChronoStopSound() {
        playToneCode(ToneGenerator.TONE_PROP_NACK, 420);
    }

    private void playTripleTone() {
        playBeepTone();
        handler.postDelayed(this::playBeepTone, 450);
        handler.postDelayed(this::playBeepTone, 900);
    }
       private void playCustomBatFile(Runnable onDone) {
        try {
            File f = new File(getFilesDir(), "bat_custom_alarm.audio");
            if (!f.exists() && batCustomAudioPath != null && !batCustomAudioPath.isEmpty()) f = new File(batCustomAudioPath);
            if (!f.exists()) { playTripleTone(); handler.postDelayed(onDone, 1350); return; }
            if (customMediaPlayer != null) { try { customMediaPlayer.stop(); customMediaPlayer.release(); } catch (Exception ignored) {} }
            customMediaPlayer = new MediaPlayer();
            customMediaPlayer.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
            customMediaPlayer.setDataSource(f.getAbsolutePath());
            customMediaPlayer.setVolume(volume, volume);
            customMediaPlayer.setOnCompletionListener(mp -> { try { mp.release(); } catch (Exception ignored) {} onDone.run(); });
            customMediaPlayer.setOnErrorListener((mp, w, e) -> { try { mp.release(); } catch (Exception ignored) {} onDone.run(); return true; });
            customMediaPlayer.prepare();
            customMediaPlayer.start();
        } catch (Exception e) {
            playTripleTone();
            handler.postDelayed(onDone, 1350);
        }
    }

    private void triggerBatteryAlert(int pct, String overrideMsg) {
        String rawMsg = (overrideMsg != null) ? overrideMsg : ((batCustomText != null && !batCustomText.trim().isEmpty()) ? batCustomText : "Bateria e la {pct}%");
        String finalMsg = rawMsg.replace("{pct}", String.valueOf(pct));
        String snd = (batSoundType != null) ? batSoundType : "triple_beep";
        int delayMs = 1350;

        vibrateDouble();
        if ("custom_file".equals(snd)) {
            playCustomBatFile(() -> speakText(finalMsg, 0.98f));
            return;
        } else if ("voice_only".equals(snd)) {
            delayMs = 50;
        } else if ("ding_dong".equals(snd)) {
            playToneCode(ToneGenerator.TONE_PROP_BEEP2, 350);
            handler.postDelayed(() -> playToneCode(ToneGenerator.TONE_PROP_ACK, 450), 420);
            delayMs = 1000;
        } else if ("siren".equals(snd)) {
            playToneCode(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 1100);
            delayMs = 1250;
        } else if ("bell".equals(snd)) {
            playToneCode(ToneGenerator.TONE_SUP_RINGTONE, 1000);
            delayMs = 1150;
        } else if ("ringtone".equals(snd)) {
            try {
                Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
                if (uri == null) uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
                Ringtone r = RingtoneManager.getRingtone(getApplicationContext(), uri);
                if (r != null) { r.play(); handler.postDelayed(r::stop, 1800); }
            } catch (Exception ignored) {}
            delayMs = 1950;
        } else {
            playTripleTone();
            delayMs = 1350;
        }
        handler.postDelayed(() -> speakText(finalMsg, 0.98f), delayMs);
    }

    private int getEffectiveStartMinuteForCalendar(Calendar c) {
        int dow = c.get(Calendar.DAY_OF_WEEK);
        boolean isWknd = (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY);
        return isWknd ? (8 * 60) : autoStartMinuteOfDay;
    }

    private boolean isQuietNightHour() {
        if (!autoScheduleEnabled) return false;
        Calendar c = Calendar.getInstance();
        int nowMin = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        int startMin = getEffectiveStartMinuteForCalendar(c);
        if (autoStopMinuteOfDay == startMin) return false;
        if (autoStopMinuteOfDay < startMin) {
            return (nowMin >= autoStopMinuteOfDay && nowMin < startMin);
        } else {
            return (nowMin >= autoStopMinuteOfDay || nowMin < startMin);
        }
    }

    private void scheduleAutoStartWakeAlarm() {
        if (!autoScheduleEnabled) return;
        AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
        if (am == null) return;
        Calendar wake = Calendar.getInstance();
        int nowMin = wake.get(Calendar.HOUR_OF_DAY) * 60 + wake.get(Calendar.MINUTE);
        int todayStartMin = getEffectiveStartMinuteForCalendar(wake);
        if (nowMin >= todayStartMin) wake.add(Calendar.DAY_OF_MONTH, 1);
        int targetStartMin = getEffectiveStartMinuteForCalendar(wake);
        if (autoStopMinuteOfDay == targetStartMin) return;

        wake.set(Calendar.HOUR_OF_DAY, targetStartMin / 60);
        wake.set(Calendar.MINUTE, targetStartMin % 60);
        wake.set(Calendar.SECOND, 0);
        wake.set(Calendar.MILLISECOND, 0);

        Intent i = new Intent(this, CeasService.class);
        i.setAction(ACT_START);
        PendingIntent pi = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            ? PendingIntent.getForegroundService(this, 8899, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
            : PendingIntent.getService(this, 8899, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent showPi = PendingIntent.getActivity(this, 8898, new Intent(this, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                am.setAlarmClock(new AlarmManager.AlarmClockInfo(wake.getTimeInMillis(), showPi), pi);
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, wake.getTimeInMillis(), pi);
            }
        } catch (Exception ignored) {}
    }

        private Set<Integer> parsePctCsv(String csv) {
        Set<Integer> set = new HashSet<>();
        if (csv == null || csv.trim().isEmpty()) return set;
        for (String part : csv.split(",")) {
            try {
                int v = Integer.parseInt(part.trim());
                if (v >= 1 && v <= 100) set.add(v);
            } catch (Exception ignored) {}
        }
        return set;
    }

    private void evaluateBatteryState(int pct, boolean isCharging) {
        if (pct < 0 || isQuietNightHour()) return;

        if (isCharging) {
            triggeredDischargePcts.clear();
            Set<Integer> targets = parsePctCsv(batChargeListCsv);
            triggeredChargePcts.removeIf(p -> p > pct);
            if (batAlarmEnabled && targets.contains(pct) && !triggeredChargePcts.contains(pct)) {
                triggeredChargePcts.add(pct);
                triggerBatteryAlert(pct, null);
            }
        } else {
            triggeredChargePcts.clear();
            Set<Integer> targets = parsePctCsv(batDischargeListCsv);
            triggeredDischargePcts.removeIf(p -> p < pct);
            if (lowBatAlarmEnabled && targets.contains(pct) && !triggeredDischargePcts.contains(pct)) {
                triggeredDischargePcts.add(pct);
                triggerBatteryAlert(pct, "Atenție, bateria a scăzut la " + pct + " la sută");
            }
        }
    }

    private void handleBatteryIntent(Intent intent) {
        if (intent == null) return;
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        if (level < 0 || scale <= 0) return;
        evaluateBatteryState(Math.round((level * 100f) / scale), plugged != 0);
    }

    private boolean isMinuteMatched(Calendar cal) {
        int m = cal.get(Calendar.MINUTE);
        if (intervalMinutes == 60 || intervalMinutes == 30 || intervalMinutes == 15) return (m % intervalMinutes) == 0;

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
            ch.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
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
         .setVisibility(Notification.VISIBILITY_SECRET).setContentIntent(pi);

        if (exModeEnabled && !"idle".equals(exPhase) && exEndTime > nowMs) {
            String title = "work".equals(exPhase) ? (exLoopEnabled ? "💪 Seria " + exSetCount : "💪 Cronometru") : "😮‍💨 Pauză";
            b.setContentTitle(title).setContentText("Volum Jos: Stop • Volum Sus: Ora")
             .setWhen(exEndTime).setShowWhen(true).setUsesChronometer(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) b.setChronometerCountDown(true);
        } else if (isRunning && nextAnnMs > nowMs) {
            b.setContentTitle("⏰ " + nextStr).setContentText(exModeEnabled ? ("Volum Jos: Cronometru (" + exDurationMinutes + "m) • Volum Sus: Ora") : "Volum Sus: Spune ora")
                          .setWhen(nextAnnMs)
             .setShowWhen(true)
             .setUsesChronometer(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) b.setChronometerCountDown(true);
            
        } else if (batAlarmEnabled || lowBatAlarmEnabled) {
            b.setContentTitle("🔋 Monitorizare baterie activă").setContentText("Volum Sus: Spune ora • Volum Jos: Cronometru").setUsesChronometer(false);
        } else {
            b.setContentTitle("⏱️ Cronometru pregătit: " + exDurationMinutes + " min").setContentText("Volum Jos: Start/Stop • Volum Sus: Ora").setUsesChronometer(false);
        }
        return b.build();
    }
    private VolumeProvider volProvider;
    private Runnable volUpPendingTask = null;
    private Runnable volDownPendingTask = null;
    private Runnable volDownDoubleCheckTask = null;
    private Runnable volHoldRepeatTask = null;
    private long lastVolUpPressMs = 0;
    private long lastVolDownPressMs = 0;
    private long lastHoldPulseMs = 0;
    private int holdDirection = 0;
    private boolean volUpLongMode = false;
    private boolean volDownLongMode = false;

    private int getRealMusicVol() {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        return (am != null) ? am.getStreamVolume(AudioManager.STREAM_MUSIC) : 8;
    }

    private int getMaxMusicVol() {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        return (am != null) ? am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : 15;
    }

        private void adjustRealVolume(int dir) {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int next = Math.max(0, Math.min(max, cur + (dir > 0 ? 1 : -1)));
            am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0);
            if (volProvider != null) {
                try {
                    volProvider.setCurrentVolume(next);
                } catch (Exception ignored) {}
            }
        }
    }

    

    private void startSmoothVolumeHold(int dir) {
        holdDirection = dir;
        lastHoldPulseMs = System.currentTimeMillis();
        adjustRealVolume(dir);
        if (volHoldRepeatTask != null) handler.removeCallbacks(volHoldRepeatTask);
        volHoldRepeatTask = new Runnable() {
            @Override
            public void run() {
                if (System.currentTimeMillis() - lastHoldPulseMs < 380 && holdDirection != 0) {
                    adjustRealVolume(holdDirection);
                    handler.postDelayed(this, 110);
                } else {
                    holdDirection = 0;
                    volUpLongMode = false;
                    volDownLongMode = false;
                }
            }
        };
        handler.postDelayed(volHoldRepeatTask, 110);
    }

    private void handleRemoteVolumeAdjust(int direction) {
        long now = System.currentTimeMillis();
        if (direction > 0) {
            long diff = now - lastVolUpPressMs;
            lastVolUpPressMs = now;
            if (volUpLongMode && diff < 500) {
                lastHoldPulseMs = now;
                return;
            }
            if (diff < 520) {
                if (volUpPendingTask != null) {
                    handler.removeCallbacks(volUpPendingTask);
                    volUpPendingTask = null;
                }
                volUpLongMode = true;
                startSmoothVolumeHold(1);
                return;
            }
            volUpLongMode = false;
            if (volUpPendingTask != null) handler.removeCallbacks(volUpPendingTask);
            volUpPendingTask = () -> {
                volUpPendingTask = null;
                if (!volUpLongMode) {
                    speakCurrentTimeNow();
                }
            };
            handler.postDelayed(volUpPendingTask, 530);
        } else if (direction < 0) {
            if (!exModeEnabled) {
                adjustRealVolume(-1);
                return;
            }
            long diff = now - lastVolDownPressMs;
            lastVolDownPressMs = now;

            if (volDownLongMode && diff < 500) {
                lastHoldPulseMs = now;
                return;
            }

            if (volDownDoubleCheckTask != null) {
                handler.removeCallbacks(volDownDoubleCheckTask);
                volDownDoubleCheckTask = null;
                volDownLongMode = true;
                startSmoothVolumeHold(-1);
                return;
            }

            volDownLongMode = false;
            if (volDownPendingTask != null && diff < 500) {
                handler.removeCallbacks(volDownPendingTask);
                volDownPendingTask = null;
                volDownDoubleCheckTask = () -> {
                    volDownDoubleCheckTask = null;
                    if (!volDownLongMode) {
                        if (!"idle".equals(exPhase)) {
                            toggleExercise();
                        } else {
                            startSpecificExercise(Math.max(1, exDurationMinutes2));
                        }
                    }
                };
                handler.postDelayed(volDownDoubleCheckTask, 130);
                return;
            }

            if (volDownPendingTask != null) handler.removeCallbacks(volDownPendingTask);
            volDownPendingTask = () -> {
                volDownPendingTask = null;
                if (!volDownLongMode) {
                    toggleExercise();
                }
            };
            handler.postDelayed(volDownPendingTask, 530);
        }
    }

    private void updateMediaSessionState() {
        if (mediaSession == null) return;
        if (isRunning) {
            volProvider = new VolumeProvider(VolumeProvider.VOLUME_CONTROL_RELATIVE, getMaxMusicVol(), getRealMusicVol()) {
                @Override public void onAdjustVolume(int direction) {
                    if (direction > 0) handler.post(() -> handleRemoteVolumeAdjust(1));
                    else if (direction < 0) handler.post(() -> handleRemoteVolumeAdjust(-1));
                }
            };
            mediaSession.setPlaybackToRemote(volProvider);
            mediaSession.setActive(true);
        } else {
            mediaSession.setPlaybackToLocal(new AudioAttributes.Builder().setLegacyStreamType(AudioManager.STREAM_MUSIC).build());
            mediaSession.setActive(false);
        }
    }

    

    private void refreshNotifNow() {
        if (isQuietNightHour() || (!isRunning && !exModeEnabled && !batAlarmEnabled && !lowBatAlarmEnabled)) {
            exPhase = "idle"; exEndTime = 0; exSetCount = 0;
            if (mediaSession != null) mediaSession.setActive(false);
            stopForeground(true); stopSelf(); return;
        }
        if (!exModeEnabled && !"idle".equals(exPhase)) { exPhase = "idle"; exEndTime = 0; exSetCount = 0; }
        updateMediaSessionState();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildLiveChronoNotif());
    }

    public void speakCurrentTimeNow() {
        long now = System.currentTimeMillis();
        if (now - lastSpeakTimeMs < 600) return;
        lastSpeakTimeMs = now;

        Calendar cal = Calendar.getInstance();
        int h = cal.get(Calendar.HOUR_OF_DAY), m = cal.get(Calendar.MINUTE);
        String txt = "Este ora " + h;
        if (m == 0) txt += " fix";
        else if (m == 1) txt += " și un minut";
        else txt += " și " + m + " minute";
        vibrateShort(80);
        speakText(txt, 0.95f);
    }

    private Runnable singlePressExTask = null;

    public void toggleExercise() {
        long now = System.currentTimeMillis();
        if (!exModeEnabled) return;

        if (!"idle".equals(exPhase)) {
            if (singlePressExTask != null) { handler.removeCallbacks(singlePressExTask); singlePressExTask = null; }
            if (now - lastToggleMs < 400) return;
            lastToggleMs = now;
            exPhase = "idle"; exEndTime = 0; exSetCount = 0; lastSpoken321 = -1;
            vibrateShort(280);
            playChronoStopSound();
            refreshNotifNow();
            return;
        }

        if (singlePressExTask != null) {
            handler.removeCallbacks(singlePressExTask);
            singlePressExTask = null;
            lastToggleMs = now;
            startSpecificExercise(Math.max(1, exDurationMinutes2));
        } else {
            lastToggleMs = now;
            singlePressExTask = () -> {
                singlePressExTask = null;
                startSpecificExercise(Math.max(1, exDurationMinutes));
            };
            handler.postDelayed(singlePressExTask, 550);
        }
    }

    private void startSpecificExercise(int mins) {
        activeExMinutes = mins;
        exPhase = "work";
        exSetCount = 1;
        lastSpoken321 = -1;
        exEndTime = System.currentTimeMillis() + mins * 60000L;
        vibrateShort(120);
        playChronoStartSound();
        if (exVoiceDurationEnabled) {
            String msg = (mins == 1) ? "Un minut" : (mins + " minute");
            handler.postDelayed(() -> speakText(msg, 1.0f), 450);
        }
        refreshNotifNow();
    }

    private static long lastAnnounceEpochMs = 0L;
    private static boolean wasRunningBeforeNight = false;
    public static boolean autoScheduleEnabled = true;
    public static int autoStopMinuteOfDay = 22 * 60;
    public static int autoStartMinuteOfDay = 7 * 60;

    private void tickSecond() {
        if (isQuietNightHour()) {
            if (isRunning) {
                wasRunningBeforeNight = true;
                isRunning = false;
                scheduleAutoStartWakeAlarm();
            }
            exPhase = "idle"; exEndTime = 0; exSetCount = 0;
            stopForeground(true);
            stopSelf();
            return;
        } else if (wasRunningBeforeNight && !isRunning) {
            wasRunningBeforeNight = false;
            isRunning = true;
            Calendar c = Calendar.getInstance();
            lastTriggeredKey = c.get(Calendar.HOUR_OF_DAY) + ":" + c.get(Calendar.MINUTE);
            scheduleExactWakeAlarm();
            refreshNotifNow();
        }
        long nowMs = System.currentTimeMillis();

        if (exModeEnabled && !"idle".equals(exPhase)) {
            long remMs = exEndTime - nowMs;
            if (remMs <= 0) {
                lastSpoken321 = -1;
                vibrateDouble();
                if ("work".equals(exPhase)) {
                    playTripleTone();
                    if (exLoopEnabled) { exPhase = "rest"; exEndTime = nowMs + exRestSeconds * 1000L; }
                    else { exPhase = "idle"; exEndTime = 0; }
                } else {
                    exPhase = "work"; exSetCount++; exEndTime = nowMs + Math.max(1, activeExMinutes) * 60000L;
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
            Calendar cNow = Calendar.getInstance();
            int h = cNow.get(Calendar.HOUR_OF_DAY), m = cNow.get(Calendar.MINUTE), s = cNow.get(Calendar.SECOND);

            String key = h + ":" + m;
            if (s <= 2 && activeHours[h] && isMinuteMatched(cNow) && !key.equals(lastTriggeredKey)) {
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
        for (int i = 7; i <= 22; i++) activeHours[i] = true;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) { wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CeasVorbitor::ServiceLock"); wakeLock.acquire(); }
        initTtsIfNeeded(null);

        batteryReceiver = new BroadcastReceiver() { @Override public void onReceive(Context context, Intent intent) { handleBatteryIntent(intent); } };
        Intent stickyBat = registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (stickyBat != null) handleBatteryIntent(stickyBat);

        mediaSession = new MediaSession(this, "CeasVorbitorSvcMedia");
        mediaSession.setCallback(new MediaSession.Callback() {});
        mediaSession.setPlaybackState(new PlaybackState.Builder()
            .setActions(0L)
            .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
            .build());
        updateMediaSessionState();
         if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioManager amCb = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (amCb != null) {
                amCb.registerAudioPlaybackCallback(new AudioManager.AudioPlaybackCallback() {
                    private boolean otherAudioPlaying = false;
                    @Override
                    public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                        int mySilentId = (silentTrack != null) ? silentTrack.getAudioSessionId() : -1;
                        boolean nowPlaying = false;
                        if (configs != null) {
                            for (AudioPlaybackConfiguration cfg : configs) {
                                if (cfg.getAudioSessionId() == mySilentId) continue;
                                int usage = cfg.getAudioAttributes().getUsage();
                                if (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME) {
                                    nowPlaying = true;
                                    break;
                                }
                            }
                        }
                        if (nowPlaying && !otherAudioPlaying) {
                            try {
                                if (mediaSession != null) mediaSession.setActive(false);
                            } catch (Exception ignored) {}
                        } else if (otherAudioPlaying && !nowPlaying) {
                            handler.postDelayed(() -> {
                                if (isRunning || exModeEnabled) {
                                    try {
                                        if (mediaSession != null) {
                                            mediaSession.setActive(false);
                                            updateMediaSessionState();
                                        }
                                    } catch (Exception ignored) {}
                                }
                            }, 1500);
                        }
                        otherAudioPlaying = nowPlaying;
                    }
                }, handler);
            }
        }
           
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACT_START.equals(intent.getAction())) {
            isRunning = true;
            wasRunningBeforeNight = false;
            lastTriggeredKey = "";
        }
        if (isQuietNightHour()) {
            if (isRunning) {
                wasRunningBeforeNight = true;
                isRunning = false;
                scheduleAutoStartWakeAlarm();
            }
            if (mediaSession != null) mediaSession.setActive(false);
            stopForeground(true); stopSelf(); return START_NOT_STICKY;
        }
        if (!isRunning && !exModeEnabled && !batAlarmEnabled && !lowBatAlarmEnabled) {
            if (mediaSession != null) mediaSession.setActive(false);
            stopForeground(true); stopSelf(); return START_NOT_STICKY;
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

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIF_ID, buildLiveChronoNotif(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NOTIF_ID, buildLiveChronoNotif());
            ticker = new Runnable() { @Override public void run() { tickSecond(); handler.postDelayed(this, 1000); } };
            handler.postDelayed(ticker, 1000);
        }

        if (intent != null && intent.getAction() != null) {
            String act = intent.getAction();
            if (ACT_START.equals(act)) {
                isRunning = true;
                lastTriggeredKey = "";
                tickSecond();
                scheduleExactWakeAlarm();
                refreshNotifNow();
            } else if (ACT_STOP.equals(act)) {
                isRunning = false; scheduleAutoStartWakeAlarm(); stopForeground(true); stopSelf(); return START_NOT_STICKY;
            }
            else if (ACT_EX_TOGGLE.equals(act)) { toggleExercise(); }
            else if (ACT_SPEAK_TIME.equals(act)) { speakCurrentTimeNow(); }
            else if (ACT_REFRESH.equals(act)) { refreshNotifNow(); }
            else if (ACT_ALARM_WAKE.equals(act)) { tickSecond(); }
            else if (ACT_TEST_BAT.equals(act)) {
                Set<Integer> s = parsePctCsv(batChargeListCsv);
                int samplePct = s.isEmpty() ? batTargetPercent : Collections.min(s);
                triggerBatteryAlert(samplePct, null);
            }
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if ((isRunning || exModeEnabled || batAlarmEnabled || lowBatAlarmEnabled) && !isQuietNightHour()) {
            Intent restart = new Intent(getApplicationContext(), CeasService.class);
            restart.setAction(ACT_REFRESH);
            PendingIntent pi = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? PendingIntent.getForegroundService(this, 1, restart, PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE)
                : PendingIntent.getService(this, 1, restart, PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE);
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 400, pi);
        }
        super.onTaskRemoved(rootIntent);
    }


    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        keepAudio = false; handler.removeCallbacks(ticker);
        try { if (batteryReceiver != null) unregisterReceiver(batteryReceiver); } catch (Exception ignored) {}
        if (customMediaPlayer != null) { try { customMediaPlayer.release(); } catch (Exception ignored) {} }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (tts != null) { tts.stop(); tts.shutdown(); }
        if (mediaSession != null) { mediaSession.setActive(false); mediaSession.release(); }
        super.onDestroy();
    }
}
