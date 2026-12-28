package dev.erkvision.ci.watchnextreader;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;

/** Disposable, read-only independent observer. Never modifies any provider or app data. */
public final class ReadRows extends Instrumentation {
    private static final String OWNER = "com.decopa.erkvision";
    private static final String PERMISSION = "android.permission.READ_TV_LISTINGS";

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            if (getTargetContext().checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED) {
                throw new SecurityException("TV listing permission not granted");
            }
            Uri uri = Uri.parse("content://android.media.tv/watch_next_program").buildUpon()
                    .appendQueryParameter("package", OWNER).build();
            JSONArray rows = new JSONArray();
            String[] columns = {"_id", "package_name", "internal_provider_id",
                    "last_playback_position_millis", "searchable", "browsable"};
            try (Cursor cursor = getTargetContext().getContentResolver()
                    .query(uri, columns, null, null, null)) {
                if (cursor == null) throw new IllegalStateException("Provider returned null cursor");
                for (String column : columns) cursor.getColumnIndexOrThrow(column);
                while (cursor.moveToNext()) {
                    if (!OWNER.equals(cursor.getString(1))) continue;
                    JSONObject row = new JSONObject();
                    row.put("id", cursor.getLong(0));
                    row.put("package", OWNER);
                    row.put("item", cursor.isNull(2) ? JSONObject.NULL : cursor.getString(2));
                    row.put("position_ms", cursor.isNull(3) ? JSONObject.NULL : cursor.getLong(3));
                    row.put("searchable", cursor.isNull(4) ? JSONObject.NULL : cursor.getInt(4));
                    row.put("browsable", cursor.isNull(5) ? JSONObject.NULL : cursor.getInt(5));
                    rows.put(row);
                }
            }
            result.putString("rows_b64", Base64.encodeToString(rows.toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
            finish(Activity.RESULT_OK, result);
        } catch (Exception error) {
            result.putString("reader_error", error.getClass().getSimpleName());
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
