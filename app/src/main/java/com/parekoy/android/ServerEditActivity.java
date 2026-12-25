package com.parekoy.android;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

/** Add New Server and Edit Server: the same fields as the web manager's server form. */
public class ServerEditActivity extends Activity {

    /** 1.9: screens follow the language picked in More options (else the phone's). */
    @Override protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }
    public static final String EXTRA_ID = "id";
    private static final int[] GENDERS = {4096, 0, 256};

    private ServerProfile profile;
    private EditText name, host, tcp, udp, nick, user, pass, motd, channel, chanPass, volume, admins;
    /** The volume box as it was when the form opened: if v changed the volume while the form was
     *  open and the box wasn't touched, Save keeps the newer volume. */
    private int openedVolume = -1;
    /** 1.9.1: the bot's status message (st), and cm. For the tests. */
    EditText status;
    CheckBox channelReplies;
    /** What the form showed when it opened: a value the owner didn't touch keeps what a command
     *  (cn, setmotd, st, cl, cm) saved while the form was open. */
    private String openedNick, openedMotd, openedStatus, openedLanguage;
    private boolean openedReplies;
    private CheckBox encrypted;
    private Spinner gender;
    /** 1.9: Bot language. Item 0 = the app's language. For the tests. */
    Spinner language;
    String[] langCodes;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String id = getIntent().getStringExtra(EXTRA_ID);
        profile = id != null ? ServerStore.get(this, id) : null;
        boolean adding = profile == null;
        if (adding) profile = new ServerProfile();
        setTitle(adding ? R.string.add_server_title : R.string.edit_server_title);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 16);
        root.setPadding(pad, pad / 2, pad, pad * 2);
        scroll.addView(root);

        root.addView(Ui.heading(this, getString(adding ? R.string.add_server_title : R.string.edit_server_title), 22));
        if (!adding && BotManager.get(this).isRunning(profile.id)) {
            root.addView(Ui.text(this, getString(R.string.running_note)));
        }

        // 1.5: every box has its label above it (it stays while typing) and a helper line where
        // the meaning isn't obvious; TalkBack reads the same label with the box.
        name = field(root, R.string.f_name, R.string.h_name, profile.name, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        host = field(root, R.string.f_host, R.string.h_host, profile.host, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        tcp = field(root, R.string.f_tcp, R.string.h_tcp, String.valueOf(profile.tcpPort), InputType.TYPE_CLASS_NUMBER);
        udp = field(root, R.string.f_udp, R.string.h_udp, String.valueOf(profile.udpPort), InputType.TYPE_CLASS_NUMBER);
        encrypted = new CheckBox(this);
        encrypted.setChecked(profile.encrypted);
        encrypted.setLayoutParams(Ui.wide(this, 12));
        Ui.onOff(encrypted, getString(R.string.f_encrypted), null);
        root.addView(encrypted);
        root.addView(Ui.help(this, getString(R.string.h_encrypted)));
        nick = field(root, R.string.f_nick, R.string.h_nick, profile.nickname, InputType.TYPE_CLASS_TEXT);
        user = field(root, R.string.f_user, R.string.h_user, profile.username, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        pass = field(root, R.string.f_pass, R.string.h_pass, profile.password, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        // 1.4: Python's "MOTD:" box, right after Pass, several lines like Python's
        motd = field(root, R.string.f_motd, R.string.f_motd_hint, profile.motd, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        motd.setSingleLine(false);
        motd.setMinLines(2);
        // 1.9.1: the status message, the same one st sets in the chat
        status = field(root, R.string.f_status, R.string.h_status, profile.status, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        openedNick = profile.nickname;
        openedMotd = profile.motd;
        openedStatus = profile.status;
        openedLanguage = profile.language;
        openedReplies = profile.channelReplies;
        channel = field(root, R.string.f_channel, R.string.h_channel, profile.channel, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        chanPass = field(root, R.string.f_chanpass, R.string.h_chanpass, profile.channelPassword, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        volume = field(root, R.string.f_volume, R.string.h_volume, String.valueOf(profile.volume), InputType.TYPE_CLASS_NUMBER);
        openedVolume = profile.volume;

        TextView gl = Ui.label(this, getString(R.string.f_gender));
        root.addView(gl);
        root.addView(Ui.help(this, getString(R.string.h_gender)));
        gender = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this, R.layout.big_spinner_item,
                new String[]{getString(R.string.g_neutral), getString(R.string.g_man), getString(R.string.g_woman)});
        ad.setDropDownViewResource(R.layout.big_spinner_dropdown_item);
        gender.setAdapter(ad);
        gender.setContentDescription(getString(R.string.f_gender));
        gender.setId(android.view.View.generateViewId());
        gender.setLayoutParams(Ui.wide(this, 4));
        gender.setBackground(fieldBox());
        for (int i = 0; i < GENDERS.length; i++) if (GENDERS[i] == profile.gender) gender.setSelection(i);
        root.addView(gender);

        // 1.9: the language the bot's messages go out in on this server
        root.addView(Ui.label(this, getString(R.string.f_bot_language)));
        root.addView(Ui.help(this, getString(R.string.h_bot_language)));
        langCodes = Lang.codes();
        String[] langNames = new String[langCodes.length + 1];
        langNames[0] = getString(R.string.bot_language_app);
        for (int i = 0; i < langCodes.length; i++) langNames[i + 1] = Lang.name(langCodes[i]);
        language = new Spinner(this);
        ArrayAdapter<String> la = new ArrayAdapter<>(this, R.layout.big_spinner_item, langNames);
        la.setDropDownViewResource(R.layout.big_spinner_dropdown_item);
        language.setAdapter(la);
        language.setContentDescription(getString(R.string.f_bot_language));
        language.setId(android.view.View.generateViewId());
        language.setLayoutParams(Ui.wide(this, 4));
        language.setBackground(fieldBox());
        for (int i = 0; i < langCodes.length; i++) if (langCodes[i].equals(profile.language)) language.setSelection(i + 1);
        root.addView(language);

        // 1.9.1, cm: replies to private requests go to the channel
        channelReplies = new CheckBox(this);
        channelReplies.setChecked(profile.channelReplies);
        channelReplies.setLayoutParams(Ui.wide(this, 12));
        Ui.onOff(channelReplies, getString(R.string.f_channel_replies), null);
        root.addView(channelReplies);
        root.addView(Ui.help(this, getString(R.string.h_channel_replies)));

        admins = field(root, R.string.f_admins, R.string.f_admins_hint, profile.admins, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        Button save = Ui.primaryButton(this, getString(R.string.save), v -> save());   // 2.15: the main action
        Button cancel = Ui.button(this, getString(R.string.cancel), null, v -> finish());
        root.addView(Ui.buttonRow(this, save, cancel));
        Ui.polish(root);

        setContentView(scroll);
    }

    /** 1.5: a labelled box with a helper line (Ui.field). */
    private EditText field(LinearLayout root, int label, int helper, String value, int type) {
        return (EditText) Ui.field(this, root, getString(label), getString(helper), value, type);
    }

    /** 1.5: the same bordered box as the text boxes, for the Gender list. */
    private android.graphics.drawable.Drawable fieldBox() {
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        // 2.15: the box follows the screen's own colour instead of being forced white, so the
        // writing in it can never end up dark on dark.
        bg.setColor(Ui.surface(this));
        bg.setCornerRadius(Ui.dp(this, 6));
        bg.setStroke(Ui.dp(this, 2), Ui.BORDER);
        return bg;
    }

    private static int number(EditText e, int fallback) {
        try { return Integer.parseInt(e.getText().toString().trim()); } catch (NumberFormatException x) { return fallback; }
    }

    private void save() {
        String h = host.getText().toString().trim();
        if (h.isEmpty()) { host.setError(getString(R.string.err_host)); host.requestFocus(); return; }
        int t = number(tcp, -1);
        if (t < 1 || t > 65535) { tcp.setError(getString(R.string.err_port)); tcp.requestFocus(); return; }
        String us = udp.getText().toString().trim();
        int u = us.isEmpty() ? t : number(udp, -1);
        if (u < 1 || u > 65535) { udp.setError(getString(R.string.err_port)); udp.requestFocus(); return; }
        int vol = number(volume, -1);
        if (vol < 0 || vol > 250) { volume.setError(getString(R.string.err_volume)); volume.requestFocus(); return; }

        profile.name = name.getText().toString().trim();
        profile.host = h;
        profile.tcpPort = t;
        profile.udpPort = u;
        profile.encrypted = encrypted.isChecked();
        profile.nickname = nick.getText().toString().trim();
        if (profile.nickname.isEmpty()) profile.nickname = "Parekoy";
        profile.username = user.getText().toString().trim();
        profile.password = pass.getText().toString();
        profile.motd = motd.getText().toString();
        profile.channel = channel.getText().toString().trim();
        profile.channelPassword = chanPass.getText().toString();
        profile.volume = vol;
        profile.gender = GENDERS[Math.max(0, gender.getSelectedItemPosition())];
        profile.admins = admins.getText().toString().trim();
        int li = language.getSelectedItemPosition();
        profile.language = li <= 0 ? "" : langCodes[li - 1];
        if (li <= 0 && openedLanguage != null && !openedLanguage.isEmpty() && !I18nHas(openedLanguage)) {
            profile.language = openedLanguage;   // a language whose file isn't there now: keep it
        }
        profile.status = status.getText().toString().trim();
        profile.channelReplies = channelReplies.isChecked();
        // st, un and xf save while the bot runs; keep what they saved since this form opened
        ServerProfile stored = ServerStore.get(this, profile.id);
        if (stored != null) {
            // 1.9.1: what the owner didn't change here keeps what a command saved since the form opened
            if (eq(profile.status, openedStatus)) profile.status = stored.status;
            if (eq(profile.nickname, openedNick)) profile.nickname = stored.nickname;
            if (eq(profile.motd, openedMotd)) profile.motd = stored.motd;
            if (eq(profile.language, openedLanguage)) profile.language = stored.language;
            if (profile.channelReplies == openedReplies) profile.channelReplies = stored.channelReplies;
            profile.autoplay = stored.autoplay;
            profile.ytm = stored.ytm;
            profile.timeAnnounce = stored.timeAnnounce;
            profile.timePack = stored.timePack;
            profile.crossfade = stored.crossfade;                    // xf has no box: keep what it saved
            if (vol == openedVolume) profile.volume = stored.volume; // a v from the chat since then wins
        }
        ServerStore.put(this, profile);
        Ui.toast(this, getString(R.string.saved, profile.title()), Toast.LENGTH_SHORT).show();
        finish();
    }

    private static boolean eq(String a, String b) {
        return (a == null ? "" : a).equals(b == null ? "" : b);
    }

    private static boolean I18nHas(String code) { return com.parekoy.bot.I18n.has(code); }
}
