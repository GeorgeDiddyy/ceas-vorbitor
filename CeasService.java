    @Override
    public void onCreate() {
        super.onCreate();
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CeasVorbitor::ServiceLock");
            wakeLock.acquire();
        }
        tts = new TextToSpeech(this, st -> { if (st == TextToSpeech.SUCCESS) tts.setLanguage(new Locale("ro", "RO")); });

        mediaSession = new MediaSession(this, "CeasVorbitorSvcMedia");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { toggleExercise(); }
            @Override public void onPause() { toggleExercise(); }
            @Override public void onSkipToNext() {
                exDurationMinutes = (exDurationMinutes >= 5) ? 1 : (exDurationMinutes + 1);
                speakText(exDurationMinutes == 1 ? "Un minut" : exDurationMinutes + " minute", 1.05f);
            }
            @Override public void onSkipToPrevious() {
                exDurationMinutes = (exDurationMinutes <= 1) ? 5 : (exDurationMinutes - 1);
                speakText(exDurationMinutes == 1 ? "Un minut" : exDurationMinutes + " minute", 1.05f);
            }
            @Override public boolean onMediaButtonEvent(Intent i) {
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
        mediaSession.setActive(true);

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

        startForeground(NOTIF_ID, buildNotif("⏰ Ceas Vorbitor activ", "Rulează în fundal"));
        ticker = new Runnable() { @Override public void run() { tickSecond(); handler.postDelayed(this, 1000); } };
        handler.postDelayed(ticker, 1000);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String act = intent.getAction();
            if (ACT_START.equals(act)) {
                isRunning = true;
                Calendar c = Calendar.getInstance();
                lastTriggeredKey = c.get(Calendar.HOUR_OF_DAY) + ":" + c.get(Calendar.MINUTE);
                updateNotificationText(true);
            } else if (ACT_STOP.equals(act)) {
                isRunning = false; exPhase = "idle";
                stopForeground(true);
                stopSelf();
                return START_NOT_STICKY;
            } else if (ACT_EX_TOGGLE.equals(act)) {
                toggleExercise();
            }
        }
        return START_STICKY;
    }

    @Override public void onTaskRemoved(Intent rootIntent) { super.onTaskRemoved(rootIntent); }
    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        isRunning = false; keepAudio = false;
        handler.removeCallbacks(ticker);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (tts != null) { tts.stop(); tts.shutdown(); }
        if (mediaSession != null) { mediaSession.setActive(false); mediaSession.release(); }
        super.onDestroy();
    }
}
