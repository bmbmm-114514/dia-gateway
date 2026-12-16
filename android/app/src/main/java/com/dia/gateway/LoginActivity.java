package com.dia.gateway;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

/**
 * 登录 Dia 账号：Atlassian SSO。
 *
 * 为什么不用内置 WebView：Dia 的账号系统把 Android System WebView 判定为不安全的浏览器，
 * 拒绝注册/登录。所以登录改在系统浏览器（Chrome 等）里进行：
 *
 *   1. 主界面填邮箱 → DiaClient.loginBegin(email) 拿 redirectUrl / state
 *   2. 本页面「在浏览器中打开登录页」→ 用 ACTION_VIEW 交给系统浏览器打开
 *   3. 用户在浏览器里登录 Atlassian，最终停在 https://auth.diabrowser.com/sso?state=…&code=…
 *      （页面空白，正常；这个回调页本身不消耗 code，旧抓包核对过）
 *   4. 用户复制地址栏整条 URL 粘回来（或「从剪贴板粘贴」）→「完成登录」
 *   5. DiaClient.loginComplete(email, state, callback) → 生成新设备 + 换 token → 存账号
 */
public class LoginActivity extends AppCompatActivity {

    public static final String EXTRA_EMAIL = "email";
    public static final String EXTRA_REDIRECT = "redirect";
    public static final String EXTRA_STATE = "state";

    private TextView tvEmail;
    private TextView tvStatus;
    private TextInputLayout tilCallback;
    private TextInputEditText etCallback;
    private LinearProgressIndicator progress;
    private MaterialButton btnOpen, btnPaste, btnComplete;

    private String email = "";
    private String state = "";
    private String redirect = "";
    private boolean busy = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Brake.init(this);
        email = nvl(getIntent().getStringExtra(EXTRA_EMAIL));
        state = nvl(getIntent().getStringExtra(EXTRA_STATE));
        redirect = nvl(getIntent().getStringExtra(EXTRA_REDIRECT));

        setContentView(R.layout.activity_login);
        tvEmail = findViewById(R.id.tv_login_email);
        tvStatus = findViewById(R.id.tv_login_status);
        tilCallback = findViewById(R.id.til_callback);
        etCallback = findViewById(R.id.et_callback);
        progress = findViewById(R.id.progress_login);
        btnOpen = findViewById(R.id.btn_open_browser);
        btnPaste = findViewById(R.id.btn_paste_clipboard);
        btnComplete = findViewById(R.id.btn_complete_login);

        tvEmail.setText("邮箱：" + email);

        btnOpen.setOnClickListener(v -> openInBrowser());
        btnPaste.setOnClickListener(v -> pasteFromClipboard());
        btnComplete.setOnClickListener(v -> completeLogin());

        if (redirect.isEmpty()) {
            setStatus("没有登录链接，请返回重试", true);
            btnOpen.setEnabled(false);
            btnComplete.setEnabled(false);
        } else {
            setStatus("点「在浏览器中打开登录页」开始登录。登录完成后把地址栏的完整链接复制回来。", false);
        }
    }

    private static String nvl(String s) { return s == null ? "" : s; }

    private void openInBrowser() {
        if (redirect.isEmpty()) return;
        try {
            Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(redirect));
            it.addCategory(Intent.CATEGORY_BROWSABLE);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
            setStatus("已在浏览器中打开登录页。登录完成后复制地址栏整条链接，粘贴到下面。", false);
        } catch (Exception e) {
            setStatus("打不开浏览器：" + e.getMessage() + "\n请手动复制链接：\n" + redirect, true);
        }
    }

    private void pasteFromClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData cd = cm.getPrimaryClip();
                if (cd != null && cd.getItemCount() > 0) {
                    CharSequence t = cd.getItemAt(0).coerceToText(this);
                    if (t != null && t.length() > 0) {
                        etCallback.setText(t.toString().trim());
                        tilCallback.setError(null);
                        setStatus("已粘贴剪贴板内容，点「完成登录」。", false);
                        return;
                    }
                }
            }
            setStatus("剪贴板里没有文本，请先在浏览器里复制地址栏链接。", true);
        } catch (Exception e) {
            setStatus("读取剪贴板失败：" + e.getMessage(), true);
        }
    }

    private void completeLogin() {
        if (busy) return;
        String raw = etCallback.getText() == null ? "" : etCallback.getText().toString().trim();
        if (raw.isEmpty()) {
            tilCallback.setError("请粘贴回调地址（或只粘贴 code）");
            return;
        }
        String[] cs = DiaClient.parseCallback(raw, state);
        if (cs[0] == null || cs[0].isEmpty()) {
            tilCallback.setError("链接里没有找到 code，请确认复制的是 auth.diabrowser.com/sso?... 整条地址");
            return;
        }
        tilCallback.setError(null);
        busy = true;
        setBusy(true);
        setStatus("正在换取凭据…", false);
        new Thread(() -> {
            try {
                Store store = new Store(this);
                String proxy = Prefs.proxy(this);
                DiaClient client = new DiaClient(store, proxy);
                Store.Account acc = client.loginComplete(email, state, raw);
                store.add(acc);
                Lg.i("登录成功：" + acc.email + " · 新设备 " + acc.uuid.substring(0, 8) + "…");
                runOnUiThread(() -> {
                    busy = false;
                    setBusy(false);
                    setStatus("✅ 登录成功：" + acc.email, false);
                    MainActivity.pendingRestart = true;
                    setResult(RESULT_OK, new Intent());
                    finish();
                });
            } catch (Exception e) {
                Lg.w("登录失败: " + e.getMessage());
                runOnUiThread(() -> {
                    busy = false;
                    setBusy(false);
                    setStatus("❌ 登录失败：" + e.getMessage(), true);
                });
            }
        }, "dia-login-complete").start();
    }

    private void setBusy(boolean b) {
        progress.setVisibility(b ? View.VISIBLE : View.GONE);
        btnOpen.setEnabled(!b && !redirect.isEmpty());
        btnPaste.setEnabled(!b);
        btnComplete.setEnabled(!b);
        etCallback.setEnabled(!b);
    }

    private void setStatus(String msg, boolean error) {
        tvStatus.setText(msg);
        int color = error ? getResources().getColor(R.color.dia_error_fg, getTheme())
                : getResources().getColor(R.color.dia_stopped_fg, getTheme());
        tvStatus.setTextColor(color);
    }
}
