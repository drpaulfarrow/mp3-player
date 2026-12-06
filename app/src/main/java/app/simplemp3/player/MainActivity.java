package app.simplemp3.player;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity implements PlayerService.Listener {

    private static final int REQ_PERMISSIONS = 1;
    private static final int REQ_PICK = 2;
    private static final String PREF_DOWNLOADS_ONLY = "downloads_only";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<Track> all = new ArrayList<>();
    private final List<Track> shown = new ArrayList<>();
    private final TrackAdapter adapter = new TrackAdapter();

    private PlayerService service;
    private boolean bound;
    private boolean downloadsOnly;
    private boolean seeking;
    private boolean askedFromButton;
    private Uri pendingUri;
    private SharedPreferences prefs;

    private int colorAccent;
    private int colorText;
    private int colorDim;

    private TextView filterAll;
    private TextView filterDownloads;
    private TextView count;
    private ListView list;
    private View empty;
    private TextView emptyText;
    private Button grant;
    private TextView nowTitle;
    private TextView nowArtist;
    private SeekBar seek;
    private TextView pos;
    private TextView dur;
    private ImageButton playButton;
    private ImageButton shuffleButton;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((PlayerService.LocalBinder) binder).service();
            service.setListener(MainActivity.this);
            playPending();
            refreshUi();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            updateProgress();
            handler.postDelayed(this, 500);
        }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        colorAccent = getColor(R.color.accent);
        colorText = getColor(R.color.text);
        colorDim = getColor(R.color.text_dim);

        prefs = getSharedPreferences("prefs", Context.MODE_PRIVATE);
        downloadsOnly = prefs.getBoolean(PREF_DOWNLOADS_ONLY, false);

        filterAll = findViewById(R.id.filter_all);
        filterDownloads = findViewById(R.id.filter_downloads);
        count = findViewById(R.id.count);
        list = findViewById(R.id.list);
        empty = findViewById(R.id.empty);
        emptyText = findViewById(R.id.empty_text);
        grant = findViewById(R.id.grant);
        nowTitle = findViewById(R.id.now_title);
        nowArtist = findViewById(R.id.now_artist);
        seek = findViewById(R.id.seek);
        pos = findViewById(R.id.pos);
        dur = findViewById(R.id.dur);
        playButton = findViewById(R.id.play);
        shuffleButton = findViewById(R.id.shuffle);

        list.setAdapter(adapter);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (service != null && position >= 0 && position < shown.size()) {
                    service.playQueue(new ArrayList<>(shown), position);
                }
            }
        });

        list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= shown.size()) return false;
                final Track t = shown.get(position);
                if (!isAdded(t)) return false;
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(getString(R.string.remove_confirm, t.title))
                        .setPositiveButton(R.string.remove, (dialog, which) -> {
                            new File(t.path).delete();
                            loadTracks(false);
                        })
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
                return true;
            }
        });
        findViewById(R.id.add).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickFiles();
            }
        });

        filterAll.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setDownloadsOnly(false);
            }
        });
        filterDownloads.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setDownloadsOnly(true);
            }
        });
        findViewById(R.id.refresh).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (hasAudioPermission()) {
                    loadTracks(true);
                } else {
                    askedFromButton = true;
                    requestPerms();
                }
            }
        });
        grant.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                askedFromButton = true;
                requestPerms();
            }
        });

        playButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (service == null) return;
                if (service.current() == null) {
                    if (!shown.isEmpty()) service.playQueue(new ArrayList<>(shown), 0);
                } else {
                    service.toggle();
                }
            }
        });
        findViewById(R.id.next).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (service != null && service.current() != null) service.next();
            }
        });
        findViewById(R.id.prev).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (service != null && service.current() != null) service.previous();
            }
        });
        shuffleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (service != null) service.setShuffle(!service.isShuffle());
            }
        });

        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser) pos.setText(formatTime(progress));
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                seeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                seeking = false;
                if (service != null) service.seekTo(bar.getProgress());
            }
        });

        if (savedInstanceState == null) {
            captureIntent(getIntent());
            if (!hasAudioPermission()) requestPerms();
        }
        refreshUi();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        captureIntent(intent);
        playPending();
    }

    @Override
    protected void onStart() {
        super.onStart();
        bound = bindService(new Intent(this, PlayerService.class), connection,
                Context.BIND_AUTO_CREATE);
        handler.post(ticker);
        if (hasAudioPermission()) {
            loadTracks(true);
        } else {
            showPermissionPrompt();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        handler.removeCallbacks(ticker);
        if (service != null) service.setListener(null);
        if (bound) {
            unbindService(connection);
            bound = false;
        }
        service = null;
    }

    // ---------------------------------------------------------------- opening a file from another app

    private void captureIntent(Intent intent) {
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction())
                && intent.getData() != null) {
            pendingUri = intent.getData();
        }
    }

    private void playPending() {
        if (service == null || pendingUri == null) return;
        Uri uri = pendingUri;
        pendingUri = null;
        List<Track> single = new ArrayList<>();
        single.add(new Track(uri, displayName(uri), "", "", null, 0));
        service.playQueue(single, 0);
    }

    private String displayName(Uri uri) {
        return stripExtension(rawName(uri));
    }

    private String rawName(Uri uri) {
        String name = null;
        try (Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (Exception ignored) {
        }
        if (name == null || name.isEmpty()) name = uri.getLastPathSegment();
        if (name == null) name = getString(R.string.app_name);
        return name;
    }

    // ---------------------------------------------------------------- adding files by hand

    private File addedDir() {
        File dir = new File(getFilesDir(), "added");
        dir.mkdirs();
        return dir;
    }

    private boolean isAdded(Track t) {
        return t.path != null && t.path.startsWith(addedDir().getAbsolutePath() + "/");
    }

    /** Opens the system file picker, which also offers the work profile where the phone allows it. */
    private void pickFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("audio/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            Toast.makeText(this, R.string.add_failed, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return;
        final List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;
        new Thread(() -> {
            int ok = 0;
            for (Uri u : uris) {
                if (copyIn(u)) ok++;
            }
            final int added = ok;
            final int failed = uris.size() - ok;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (failed > 0) {
                    Toast.makeText(this, R.string.add_failed, Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, getString(R.string.added_count, added),
                            Toast.LENGTH_SHORT).show();
                }
                if (added > 0) {
                    downloadsOnly = false;
                    prefs.edit().putBoolean(PREF_DOWNLOADS_ONLY, false).apply();
                    loadTracks(false);
                }
            });
        }).start();
    }

    /** Copies a picked file into the app's own storage so it stays playable later. */
    private boolean copyIn(Uri uri) {
        String name = rawName(uri).replaceAll("[/\\\\:*?\"<>|]", "_");
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : ".mp3";
        File dir = addedDir();
        File out = new File(dir, base + ext);
        int n = 1;
        while (out.exists()) {
            out = new File(dir, base + " (" + n++ + ")" + ext);
        }
        boolean ok = false;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in != null) {
                try (OutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[65536];
                    int r;
                    while ((r = in.read(buf)) > 0) {
                        os.write(buf, 0, r);
                    }
                }
                ok = out.length() > 0;
            }
        } catch (Exception ignored) {
        }
        if (!ok) out.delete();
        return ok;
    }

    private List<Track> addedTracks() {
        List<Track> out = new ArrayList<>();
        File[] files = addedDir().listFiles();
        if (files == null) return out;
        Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        String folder = getString(R.string.added);
        for (File f : files) {
            if (!f.isFile()) continue;
            String title = stripExtension(f.getName());
            String artist = "";
            long duration = 0;
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                r.setDataSource(f.getAbsolutePath());
                String t = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                if (t != null && !t.trim().isEmpty()) title = t.trim();
                String a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                if (a != null) artist = a.trim();
                String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) duration = Long.parseLong(d);
            } catch (Exception ignored) {
            } finally {
                try {
                    r.release();
                } catch (Exception ignored) {
                }
            }
            out.add(new Track(Uri.fromFile(f), title, artist, folder, f.getAbsolutePath(), duration));
        }
        return out;
    }

    // ---------------------------------------------------------------- permissions

    private String audioPermission() {
        return Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_AUDIO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean hasAudioPermission() {
        return checkSelfPermission(audioPermission()) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPerms() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{
                    Manifest.permission.READ_MEDIA_AUDIO,
                    Manifest.permission.POST_NOTIFICATIONS}, REQ_PERMISSIONS);
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE},
                    REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_PERMISSIONS) return;
        boolean fromButton = askedFromButton;
        askedFromButton = false;
        if (hasAudioPermission()) {
            loadTracks(true);
            return;
        }
        showPermissionPrompt();
        if (fromButton && !shouldShowRequestPermissionRationale(audioPermission())) {
            // The system will no longer show its dialog, so send the user to the app's settings.
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null)));
            } catch (Exception ignored) {
            }
        }
    }

    private void showPermissionPrompt() {
        all.clear();
        shown.clear();
        adapter.notifyDataSetChanged();
        count.setText("");
        empty.setVisibility(View.VISIBLE);
        emptyText.setText(R.string.need_permission);
        grant.setVisibility(View.VISIBLE);
        updateFilterChips();
    }

    // ---------------------------------------------------------------- finding MP3s

    private void loadTracks(final boolean scan) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<Track> result = queryTracks();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        all.clear();
                        all.addAll(result);
                        applyFilter();
                    }
                });
                if (scan) scanFolders(result);
            }
        }).start();
    }

    private List<Track> queryTracks() {
        List<Track> out = new ArrayList<>();
        try {
            out.addAll(addedTracks());
        } catch (Exception ignored) {
        }
        String[] projection = {
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.DATA,
                MediaStore.Audio.Media.DISPLAY_NAME,
        };
        String selection = MediaStore.Audio.Media.MIME_TYPE + "=? OR "
                + MediaStore.Audio.Media.DISPLAY_NAME + " LIKE ?";
        String[] args = {"audio/mpeg", "%.mp3"};
        try (Cursor c = getContentResolver().query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection, selection, args,
                MediaStore.Audio.Media.DATE_ADDED + " DESC")) {
            if (c == null) return out;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String title = c.getString(1);
                String artist = c.getString(2);
                long duration = c.getLong(3);
                String path = c.getString(4);
                String name = c.getString(5);
                if (title == null || title.isEmpty()) {
                    title = name == null ? "Unknown" : stripExtension(name);
                }
                if (artist == null || artist.equals("<unknown>")) artist = "";
                String folder = "";
                if (path != null) {
                    File parent = new File(path).getParentFile();
                    if (parent != null) folder = parent.getName();
                }
                Uri uri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
                out.add(new Track(uri, title, artist, folder, path, duration));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Asks Android to index any MP3 in Downloads or Music that it has not picked up yet. */
    private void scanFolders(List<Track> known) {
        Set<String> knownPaths = new HashSet<>();
        for (Track t : known) {
            if (t.path != null) knownPaths.add(t.path);
        }
        List<String> found = new ArrayList<>();
        try {
            collectMp3s(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), 2, knownPaths, found);
            collectMp3s(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MUSIC), 2, knownPaths, found);
        } catch (Exception ignored) {
        }
        if (found.isEmpty()) return;
        final AtomicInteger left = new AtomicInteger(found.size());
        MediaScannerConnection.scanFile(getApplicationContext(),
                found.toArray(new String[0]), null,
                new MediaScannerConnection.OnScanCompletedListener() {
                    @Override
                    public void onScanCompleted(String path, Uri uri) {
                        if (left.decrementAndGet() == 0) {
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    if (!isDestroyed() && hasAudioPermission()) loadTracks(false);
                                }
                            });
                        }
                    }
                });
    }

    private void collectMp3s(File dir, int depth, Set<String> known, List<String> out) {
        if (dir == null || found(out)) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                if (depth > 0 && !f.getName().startsWith(".")) {
                    collectMp3s(f, depth - 1, known, out);
                }
            } else if (f.getName().toLowerCase().endsWith(".mp3")
                    && !known.contains(f.getAbsolutePath())) {
                out.add(f.getAbsolutePath());
            }
        }
    }

    private static boolean found(List<String> out) {
        return out.size() >= 500;
    }

    // ---------------------------------------------------------------- UI

    private void setDownloadsOnly(boolean on) {
        downloadsOnly = on;
        prefs.edit().putBoolean(PREF_DOWNLOADS_ONLY, on).apply();
        if (hasAudioPermission()) {
            applyFilter();
        } else {
            updateFilterChips();
        }
    }

    private void updateFilterChips() {
        filterAll.setTextColor(downloadsOnly ? colorDim : colorAccent);
        filterDownloads.setTextColor(downloadsOnly ? colorAccent : colorDim);
    }

    private void applyFilter() {
        shown.clear();
        for (Track t : all) {
            if (!downloadsOnly || t.inDownloads()) shown.add(t);
        }
        adapter.notifyDataSetChanged();
        updateFilterChips();
        count.setText(shown.isEmpty() ? "" : String.valueOf(shown.size()));
        grant.setVisibility(View.GONE);
        if (shown.isEmpty()) {
            empty.setVisibility(View.VISIBLE);
            emptyText.setText(downloadsOnly && !all.isEmpty()
                    ? R.string.no_downloads : R.string.no_tracks);
        } else {
            empty.setVisibility(View.GONE);
        }
    }

    @Override
    public void onPlayerChanged() {
        refreshUi();
    }

    private void refreshUi() {
        Track cur = service == null ? null : service.current();
        if (cur == null) {
            nowTitle.setText(R.string.nothing_playing);
            nowArtist.setText("");
        } else {
            nowTitle.setText(cur.title);
            nowArtist.setText(cur.artist);
        }
        boolean playing = service != null && service.wantsToPlay();
        playButton.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        playButton.setContentDescription(getString(playing ? R.string.pause : R.string.play));
        boolean shuffle = service != null && service.isShuffle();
        shuffleButton.setColorFilter(shuffle ? colorAccent : colorDim);
        adapter.notifyDataSetChanged();
        updateProgress();
    }

    private void updateProgress() {
        int duration = service == null ? 0 : service.getDuration();
        int position = service == null ? 0 : service.getPosition();
        if (!seeking) {
            seek.setMax(Math.max(duration, 1));
            seek.setProgress(Math.min(position, Math.max(duration, 1)));
            pos.setText(formatTime(position));
        }
        dur.setText(formatTime(duration));
    }

    private static String formatTime(long ms) {
        long totalSeconds = Math.max(0, ms) / 1000;
        long minutes = totalSeconds / 60;
        long seconds = totalSeconds % 60;
        return minutes + ":" + (seconds < 10 ? "0" : "") + seconds;
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private final class TrackAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return shown.size();
        }

        @Override
        public Object getItem(int position) {
            return shown.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = LayoutInflater.from(MainActivity.this)
                        .inflate(R.layout.item_track, parent, false);
            }
            Track t = shown.get(position);
            TextView title = v.findViewById(R.id.title);
            TextView subtitle = v.findViewById(R.id.subtitle);
            TextView duration = v.findViewById(R.id.duration);

            Track cur = service == null ? null : service.current();
            boolean isCurrent = cur != null && cur.uri.equals(t.uri);
            title.setText(t.title);
            title.setTextColor(isCurrent ? colorAccent : colorText);

            String sub;
            if (!t.artist.isEmpty() && !t.folder.isEmpty()) {
                sub = t.artist + "  ·  " + t.folder;
            } else {
                sub = t.artist.isEmpty() ? t.folder : t.artist;
            }
            subtitle.setText(sub);
            duration.setText(t.duration > 0 ? formatTime(t.duration) : "");
            return v;
        }
    }
}
