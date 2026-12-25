package com.parekoy.android;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.parekoy.bot.GeminiLive;

/** 1.8: More options, Gemini API key: the key for gm (the Gemini voice chat), hidden unless Show key is on. */
public class GeminiKeyActivity extends Activity {

    /** 1.9: screens follow the language picked in More options (else the phone's). */
    @Override protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }
    EditText key;
    CheckBox show;
    TextView result;
    Button test, save, remove, voice;
    private static final String[] VOICES = {"Default", "Puck", "Charon", "Kore", "Fenrir", "Aoede", "Leda", "Orus", "Zephyr"};

    private static final int HIDDEN = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
    private static final int SHOWN = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle(R.string.gemini_key);
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 16);
        root.setPadding(pad, Ui.dp(this, 8), pad, pad);
        scroll.addView(root);

        root.addView(Ui.text(this, getString(R.string.gemini_key_hint)));
        key = (EditText) Ui.field(this, root, getString(R.string.gemini_key_field), getString(R.string.h_gemini_key),
                GeminiKeyStore.load(this), HIDDEN);
        if (android.os.Build.VERSION.SDK_INT >= 26) key.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        show = new CheckBox(this);
        show.setLayoutParams(Ui.wide(this, 8));
        Ui.onOff(show, getString(R.string.gemini_show_key), null);
        show.setOnCheckedChangeListener((v, on) -> {
            int sel = key.getSelectionEnd();
            key.setInputType(on ? SHOWN : HIDDEN);
            key.setSelection(Math.max(0, Math.min(sel, key.length())));
        });
        root.addView(show);

        voice = Ui.button(this, "Gemini voice: " + GeminiKeyStore.voice(this), null, v -> {
            String[] labels = VOICES.clone(); labels[0] = "Default (Puck)";
            new Ui.Dialog(this).setTitle("Gemini voice").setItems(labels, (d, which) -> {
                String chosen = which == 0 ? "Puck" : VOICES[which];
                GeminiKeyStore.saveVoice(this, chosen);
                // 1.9.22: this label went straight to the screen, so a translated phone still showed English
                voice.setText(Lang.fmt("Gemini voice: {0}", which == 0 ? Lang.ui("Default") : chosen));
            }).setNegativeButton(R.string.cancel, null).show();
        });
        voice.setLayoutParams(Ui.wide(this, 12)); root.addView(voice);
        test = Ui.button(this, getString(R.string.gemini_test), null, v -> runTest());
        test.setLayoutParams(Ui.wide(this, 16));
        root.addView(test);
        result = Ui.text(this, "");
        result.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(result);
        save = Ui.primaryButton(this, getString(R.string.save), v -> {
            GeminiKeyStore.save(this, key.getText().toString());
            Ui.toast(this, key.getText().toString().trim().isEmpty()
                    ? getString(R.string.gemini_removed) : getString(R.string.gemini_saved), android.widget.Toast.LENGTH_LONG).show();
            finish();
        });
        save.setLayoutParams(Ui.wide(this, 16));
        root.addView(save);
        remove = Ui.button(this, getString(R.string.gemini_remove), null, v -> {
            GeminiKeyStore.save(this, "");
            key.setText("");
            result.setText(R.string.gemini_removed);
        });
        remove.setLayoutParams(Ui.wide(this, 8));
        root.addView(remove);
        Ui.polish(root);
        setContentView(scroll);
    }

    private void runTest() {
        final String k = key.getText().toString();
        result.setText(R.string.gemini_testing);
        test.setEnabled(false);
        new Thread(() -> {
            final String r = GeminiLive.testKey(k);
            runOnUiThread(() -> { result.setText(r); test.setEnabled(true); });
        }, "gemini-key-test").start();
    }
}
