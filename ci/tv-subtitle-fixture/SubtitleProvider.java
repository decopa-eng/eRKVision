package dev.erkvision.ci.subtitlefixture;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Only one constant synthetic file; no access to device storage or other paths. */
public final class SubtitleProvider extends ContentProvider {
    static final String NAME = "erkvision-tv-fixture.srt";
    static final Uri URI = Uri.parse("content://dev.erkvision.ci.subtitlefixture.document/" + NAME);
    static final byte[] BODY = ("1\n00:00:00,000 --> 00:03:00,000\nSynthetic TV subtitle\n").getBytes(StandardCharsets.UTF_8);
    @Override public boolean onCreate() { return true; }
    private void requireUri(Uri uri) {
        if (!URI.equals(uri)) throw new IllegalArgumentException("Unknown fixture URI");
    }
    @Override public String getType(Uri uri) { requireUri(uri); return "application/x-subrip"; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        requireUri(uri);
        String[] columns = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        MatrixCursor result = new MatrixCursor(columns);
        Object[] row = new Object[columns.length];
        for (int i=0;i<columns.length;i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) row[i]=NAME;
            if (OpenableColumns.SIZE.equals(columns[i])) row[i]=BODY.length;
        }
        result.addRow(row);
        return result;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        requireUri(uri);
        if (!"r".equals(mode)) throw new FileNotFoundException("Read only");
        File file = new File(getContext().getCacheDir(), NAME);
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(BODY); }
        catch (IOException e) { throw new FileNotFoundException("Cannot write synthetic fixture"); }
        ParcelFileDescriptor fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        Log.i("ERKSubtitleFixture", "READ_OPEN_OK");
        return fd;
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
