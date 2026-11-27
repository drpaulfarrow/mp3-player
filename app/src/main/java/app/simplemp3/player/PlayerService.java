package app.simplemp3.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.widget.Toast;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

public class PlayerService extends Service implements
        MediaPlayer.OnPreparedListener,
        MediaPlayer.OnCompletionListener,
        MediaPlayer.OnErrorListener,
        AudioManager.OnAudioFocusChangeListener {

    static final String ACTION_TOGGLE = "app.simplemp3.player.TOGGLE";
    static final String ACTION_NEXT = "app.simplemp3.player.NEXT";
    static final String ACTION_PREV = "app.simplemp3.player.PREV";
    static final String ACTION_STOP = "app.simplemp3.player.STOP";

    private static final String CHANNEL = "playback";
    private static final int NOTIF_ID = 1;

    interface Listener {
        void onPlayerChanged();
    }

    final class LocalBinder extends Binder {
        PlayerService service() {
            return PlayerService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<Track> queue = new ArrayList<>();
    private final ArrayDeque<Integer> history = new ArrayDeque<>();
    private final Random random = new Random();

    private int index = -1;
    private MediaPlayer player;
    private boolean prepared;
    private boolean playWhenReady;
    private boolean shuffle;
    private boolean hasFocus;
    private boolean resumeOnFocusGain;
    private boolean noisyRegistered;
    private boolean foreground;
    private boolean started;
    private int errorCount;
    private Listener listener;

    private MediaSession session;
    private AudioManager audioManager;
    private AudioAttributes audioAttributes;
    private AudioFocusRequest focusRequest;
    private NotificationManager notificationManager;

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            pause();
        }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);

        NotificationChannel channel = new NotificationChannel(
                CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        notificationManager.createNotificationChannel(channel);

        audioAttributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(audioAttributes)
                .setOnAudioFocusChangeListener(this, handler)
                .build();

        session = new MediaSession(this, "MP3Player");
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                play();
            }

            @Override
            public void onPause() {
                pause();
            }

            @Override
            public void onSkipToNext() {
                next();
            }

            @Override
            public void onSkipToPrevious() {
                previous();
            }

            @Override
            public void onSeekTo(long pos) {
                seekTo((int) pos);
            }

            @Override
            public void onStop() {
                stopEverything();
            }
        });
        session.setSessionActivity(activityIntent());
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        started = true;
        // Every start may have come from startForegroundService, so always go foreground first.
        startForegroundSafe(buildNotification());

        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action) || index < 0) {
            stopEverything();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE.equals(action)) {
            toggle();
        } else if (ACTION_NEXT.equals(action)) {
            next();
        } else if (ACTION_PREV.equals(action)) {
            previous();
        } else {
            publish();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!playWhenReady) {
            stopEverything();
        }
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        releasePlayer();
        unregisterNoisy();
        abandonFocus();
        session.release();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- public API

    void setListener(Listener l) {
        listener = l;
    }

    void playQueue(List<Track> tracks, int startIndex) {
        if (tracks == null || tracks.isEmpty()) return;
        queue.clear();
        queue.addAll(tracks);
        history.clear();
        errorCount = 0;
        playIndex(Math.max(0, Math.min(startIndex, queue.size() - 1)));
    }

    Track current() {
        return index >= 0 && index < queue.size() ? queue.get(index) : null;
    }

    boolean wantsToPlay() {
        return playWhenReady;
    }

    boolean isShuffle() {
        return shuffle;
    }

    void setShuffle(boolean on) {
        shuffle = on;
        notifyListener();
    }

    int getPosition() {
        if (player != null && prepared) {
            try {
                return player.getCurrentPosition();
            } catch (IllegalStateException ignored) {
            }
        }
        return 0;
    }

    int getDuration() {
        if (player != null && prepared) {
            try {
                int d = player.getDuration();
                if (d > 0) return d;
            } catch (IllegalStateException ignored) {
            }
        }
        Track t = current();
        return t == null ? 0 : (int) t.duration;
    }

    void toggle() {
        if (playWhenReady) {
            pause();
        } else {
            play();
        }
    }

    void play() {
        if (index < 0) return;
        if (player == null) {
            playIndex(index);
            return;
        }
        playWhenReady = true;
        ensureStarted();
        if (prepared) {
            startPlayback();
        } else {
            publish();
        }
    }

    void pause() {
        pauseInternal(true);
    }

    void next() {
        if (queue.isEmpty()) return;
        int n;
        if (shuffle && queue.size() > 1) {
            do {
                n = random.nextInt(queue.size());
            } while (n == index);
        } else {
            n = (index + 1) % queue.size();
        }
        if (index >= 0) {
            history.push(index);
            if (history.size() > 200) history.removeLast();
        }
        playIndex(n);
    }

    void previous() {
        if (queue.isEmpty()) return;
        if (getPosition() > 3000) {
            seekTo(0);
            return;
        }
        int n;
        if (!history.isEmpty()) {
            n = history.pop();
            if (n < 0 || n >= queue.size()) n = 0;
        } else {
            n = (index - 1 + queue.size()) % queue.size();
        }
        playIndex(n);
    }

    void seekTo(int ms) {
        if (player != null && prepared) {
            try {
                player.seekTo(ms);
            } catch (IllegalStateException ignored) {
            }
            publish();
        }
    }

    // ---------------------------------------------------------------- playback

    private void playIndex(int i) {
        index = i;
        playWhenReady = true;
        releasePlayer();
        Track t = queue.get(i);
        MediaPlayer p = new MediaPlayer();
        player = p;
        try {
            p.setAudioAttributes(audioAttributes);
            p.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            p.setOnPreparedListener(this);
            p.setOnCompletionListener(this);
            p.setOnErrorListener(this);
            p.setDataSource(this, t.uri);
            p.prepareAsync();
        } catch (Exception e) {
            onPlaybackFailed();
            return;
        }
        ensureStarted();
        publish();
    }

    private void startPlayback() {
        if (player == null || !prepared) return;
        if (!requestFocus()) {
            playWhenReady = false;
            publish();
            return;
        }
        try {
            player.start();
        } catch (IllegalStateException e) {
            onPlaybackFailed();
            return;
        }
        session.setActive(true);
        registerNoisy();
        publish();
    }

    private void pauseInternal(boolean giveUpFocus) {
        playWhenReady = false;
        if (player != null && prepared) {
            try {
                if (player.isPlaying()) player.pause();
            } catch (IllegalStateException ignored) {
            }
        }
        unregisterNoisy();
        if (giveUpFocus) {
            resumeOnFocusGain = false;
            abandonFocus();
        }
        publish();
    }

    private void onPlaybackFailed() {
        releasePlayer();
        errorCount++;
        if (errorCount < Math.min(queue.size(), 3)) {
            next();
            return;
        }
        errorCount = 0;
        playWhenReady = false;
        unregisterNoisy();
        abandonFocus();
        Toast.makeText(this, R.string.cannot_play, Toast.LENGTH_SHORT).show();
        publish();
    }

    private void stopEverything() {
        playWhenReady = false;
        releasePlayer();
        unregisterNoisy();
        resumeOnFocusGain = false;
        abandonFocus();
        index = -1;
        queue.clear();
        history.clear();
        session.setActive(false);
        try {
            stopForeground(true);
        } catch (RuntimeException ignored) {
        }
        foreground = false;
        notificationManager.cancel(NOTIF_ID);
        started = false;
        stopSelf();
        notifyListener();
    }

    private void releasePlayer() {
        prepared = false;
        if (player != null) {
            MediaPlayer p = player;
            player = null;
            try {
                p.setOnPreparedListener(null);
                p.setOnCompletionListener(null);
                p.setOnErrorListener(null);
                p.release();
            } catch (RuntimeException ignored) {
            }
        }
    }

    @Override
    public void onPrepared(MediaPlayer mp) {
        if (mp != player) return;
        prepared = true;
        errorCount = 0;
        if (playWhenReady) {
            startPlayback();
        } else {
            publish();
        }
    }

    @Override
    public void onCompletion(MediaPlayer mp) {
        if (mp != player) return;
        errorCount = 0;
        if (!shuffle && index >= queue.size() - 1) {
            // End of the list: stop here, ready to start again from the top of this track.
            playWhenReady = false;
            unregisterNoisy();
            abandonFocus();
            try {
                player.seekTo(0);
            } catch (IllegalStateException ignored) {
            }
            publish();
        } else {
            next();
        }
    }

    @Override
    public boolean onError(MediaPlayer mp, int what, int extra) {
        if (mp == player) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    onPlaybackFailed();
                }
            });
        }
        return true;
    }

    // ---------------------------------------------------------------- audio focus and headphones

    private boolean requestFocus() {
        if (hasFocus) return true;
        hasFocus = audioManager.requestAudioFocus(focusRequest)
                == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return hasFocus;
    }

    private void abandonFocus() {
        if (hasFocus) {
            audioManager.abandonAudioFocusRequest(focusRequest);
            hasFocus = false;
        }
    }

    @Override
    public void onAudioFocusChange(int change) {
        if (change == AudioManager.AUDIOFOCUS_GAIN) {
            hasFocus = true;
            if (resumeOnFocusGain) {
                resumeOnFocusGain = false;
                play();
            }
        } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
            hasFocus = false;
            resumeOnFocusGain = false;
            pauseInternal(false);
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            boolean wasPlaying = playWhenReady;
            hasFocus = false;
            pauseInternal(false);
            resumeOnFocusGain = wasPlaying;
        }
        // Ducking is handled by the system.
    }

    private void registerNoisy() {
        if (noisyRegistered) return;
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(noisyReceiver, filter);
        }
        noisyRegistered = true;
    }

    private void unregisterNoisy() {
        if (!noisyRegistered) return;
        try {
            unregisterReceiver(noisyReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        noisyRegistered = false;
    }

    // ---------------------------------------------------------------- session and notification

    private void ensureStarted() {
        if (started) return;
        try {
            startForegroundService(new Intent(this, PlayerService.class));
            started = true;
        } catch (RuntimeException ignored) {
        }
    }

    private void publish() {
        updateSession();
        Notification n = buildNotification();
        if (playWhenReady && index >= 0) {
            startForegroundSafe(n);
        } else {
            if (foreground) {
                try {
                    stopForeground(false);
                } catch (RuntimeException ignored) {
                }
                foreground = false;
            }
            if (index >= 0) {
                try {
                    notificationManager.notify(NOTIF_ID, n);
                } catch (RuntimeException ignored) {
                }
            }
        }
        notifyListener();
    }

    private void notifyListener() {
        if (listener != null) listener.onPlayerChanged();
    }

    private void startForegroundSafe(Notification n) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, n);
            }
            foreground = true;
        } catch (RuntimeException ignored) {
            // The system refused (app in the background); playback itself still works.
        }
    }

    private void updateSession() {
        Track t = current();
        if (t != null) {
            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, t.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, t.artist)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, getDuration())
                    .build());
        }
        int state;
        if (t == null) {
            state = PlaybackState.STATE_NONE;
        } else if (!playWhenReady) {
            state = PlaybackState.STATE_PAUSED;
        } else {
            state = prepared ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_BUFFERING;
        }
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY
                        | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_STOP)
                .setState(state, getPosition(), state == PlaybackState.STATE_PLAYING ? 1f : 0f)
                .build());
    }

    private PendingIntent activityIntent() {
        Intent i = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent serviceIntent(String action, int requestCode) {
        Intent i = new Intent(this, PlayerService.class).setAction(action);
        return PendingIntent.getForegroundService(this, requestCode, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification.Action action(int icon, int label, String action, int requestCode) {
        return new Notification.Action.Builder(
                Icon.createWithResource(this, icon), getString(label),
                serviceIntent(action, requestCode)).build();
    }

    private Notification buildNotification() {
        Track t = current();
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_note)
                .setContentTitle(t == null ? getString(R.string.app_name) : t.title)
                .setContentIntent(activityIntent())
                .setDeleteIntent(serviceIntent(ACTION_STOP, 4))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setOngoing(playWhenReady);
        if (t != null) {
            if (!t.artist.isEmpty()) b.setContentText(t.artist);
            b.addAction(action(R.drawable.ic_prev, R.string.previous, ACTION_PREV, 1));
            if (playWhenReady) {
                b.addAction(action(R.drawable.ic_pause, R.string.pause, ACTION_TOGGLE, 2));
            } else {
                b.addAction(action(R.drawable.ic_play, R.string.play, ACTION_TOGGLE, 2));
            }
            b.addAction(action(R.drawable.ic_next, R.string.next, ACTION_NEXT, 3));
            b.setStyle(new Notification.MediaStyle()
                    .setMediaSession(session.getSessionToken())
                    .setShowActionsInCompactView(0, 1, 2));
        }
        return b.build();
    }
}
