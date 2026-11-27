package app.simplemp3.player;

import android.net.Uri;

final class Track {
    final Uri uri;
    final String title;
    final String artist;
    final String folder;
    final String path;
    final long duration;

    Track(Uri uri, String title, String artist, String folder, String path, long duration) {
        this.uri = uri;
        this.title = title == null ? "" : title;
        this.artist = artist == null ? "" : artist;
        this.folder = folder == null ? "" : folder;
        this.path = path;
        this.duration = duration;
    }

    boolean inDownloads() {
        return path != null && path.toLowerCase().contains("/download");
    }
}
