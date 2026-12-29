package dev.erkvision.ci.subtitlefixture;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;

public final class PickSubtitle extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (!Intent.ACTION_GET_CONTENT.equals(getIntent().getAction())) {
            finish();
            return;
        }
        Button pick = new Button(this);
        pick.setText("Select synthetic subtitle");
        pick.setFocusable(true);
        setContentView(pick);
        pick.requestFocus();
        pick.setOnClickListener(v -> {
            Intent result = new Intent().setData(SubtitleProvider.URI);
            result.setClipData(ClipData.newRawUri("Synthetic subtitle", SubtitleProvider.URI));
            result.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            setResult(RESULT_OK, result);
            finish();
        });
    }
}
