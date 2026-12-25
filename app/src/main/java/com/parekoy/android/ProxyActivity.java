package com.parekoy.android;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import com.parekoy.bot.ProxyBridge;

/**
 * 1.4: More options, Proxy. For listeners in countries that block YouTube (Iran). When it's on,
 * only YouTube goes through the proxy: yt-dlp, the YouTube lookups and the song's stream.
 * TeamTalk, the radio, Aparat and everything else go straight out as before.
 */
public class ProxyActivity extends Activity {

    /** 1.9: screens follow the language picked in More options (else the phone's). */
    @Override protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }
    CheckBox on;
    RadioButton http, socks;
    EditText host, port, user, pass;
    TextView result;
    Button test, save;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle(R.string.proxy);
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 16);
        root.setPadding(pad, Ui.dp(this, 8), pad, pad);
        scroll.addView(root);

        ProxyBridge.Settings s = ProxyStore.load(this);
        root.addView(Ui.text(this, getString(R.string.proxy_hint)));
        on = new CheckBox(this);
        on.setChecked(s.on);
        on.setLayoutParams(Ui.wide(this, 12));
        Ui.onOff(on, getString(R.string.proxy_on), null); // 1.5: "Use a proxy for YouTube: On"
        root.addView(on);

        TextView tl = Ui.label(this, getString(R.string.proxy_type));
        root.addView(tl);
        root.addView(Ui.help(this, getString(R.string.h_proxy_type)));
        RadioGroup g = new RadioGroup(this);
        http = new RadioButton(this);
        http.setText(Lang.ui("HTTP"));
        http.setId(android.view.View.generateViewId());
        socks = new RadioButton(this);
        socks.setText(Lang.ui("SOCKS5"));
        socks.setId(android.view.View.generateViewId());
        g.addView(http);
        g.addView(socks);
        g.setContentDescription(getString(R.string.proxy_type));
        (s.type.equals("socks5") ? socks : http).setChecked(true);
        root.addView(g);

        host = field(root, R.string.proxy_host, R.string.h_proxy_host, s.host, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        port = field(root, R.string.proxy_port, R.string.h_proxy_port, s.port > 0 ? String.valueOf(s.port) : "", InputType.TYPE_CLASS_NUMBER);
        user = field(root, R.string.proxy_user, R.string.h_proxy_user, s.user, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        pass = field(root, R.string.proxy_pass, 0, s.pass, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        test = Ui.button(this, getString(R.string.proxy_test), null, v -> runTest());
        test.setLayoutParams(Ui.wide(this, 16));
        root.addView(test);
        result = Ui.text(this, "");
        result.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(result);
        save = Ui.primaryButton(this, getString(R.string.save), v -> {
            ProxyBridge.Settings ns = read(on.isChecked());
            if (ns.on && !ns.usable()) { result.setText(R.string.proxy_need_host); return; }
            ProxyStore.save(this, ns);
            Ui.toast(this, ns.on ? getString(R.string.proxy_saved_on) : getString(R.string.proxy_saved_off), android.widget.Toast.LENGTH_LONG).show();
            finish();
        });
        save.setLayoutParams(Ui.wide(this, 16));
        root.addView(save);
        Ui.polish(root);
        setContentView(scroll);
    }

    /** 1.5: a labelled box (Ui.field), with a helper line when helper isn't 0. */
    private EditText field(LinearLayout root, int label, int helper, String value, int type) {
        EditText e = (EditText) Ui.field(this, root, getString(label), helper == 0 ? null : getString(helper), value, type);
        if (android.os.Build.VERSION.SDK_INT >= 26) e.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        return e;
    }

    ProxyBridge.Settings read(boolean isOn) {
        int p;
        try { p = Integer.parseInt(port.getText().toString().trim()); } catch (Exception e) { p = 0; }
        return new ProxyBridge.Settings(isOn, socks.isChecked() ? "socks5" : "http", host.getText().toString(), p,
                user.getText().toString().trim(), pass.getText().toString());
    }

    private void runTest() {
        final ProxyBridge.Settings s = read(true);
        result.setText(R.string.proxy_testing);
        test.setEnabled(false);
        new Thread(() -> {
            final String r = ProxyBridge.test(s);
            runOnUiThread(() -> { result.setText(r); test.setEnabled(true); });
        }, "proxy-test").start();
    }
}
