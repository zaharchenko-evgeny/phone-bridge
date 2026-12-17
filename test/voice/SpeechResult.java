package bridge.fixture.voice;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import java.util.ArrayList;
import java.util.Collections;

// Disposable AOSP emulator only. No microphone, network or production code dependency.
public final class SpeechResult extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Intent request = getIntent();
        if ("bridge.phone".equals(getCallingPackage()) &&
            RecognizerIntent.ACTION_RECOGNIZE_SPEECH.equals(request.getAction()) &&
            request.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false) &&
            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM.equals(request.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL))) {
            ArrayList<String> results = new ArrayList<>(Collections.singletonList("Set a timer for five minutes"));
            setResult(RESULT_OK, new Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, results));
        }
        finish();
    }
}
