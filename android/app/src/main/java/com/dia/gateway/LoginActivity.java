package com.dia.gateway;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.regex.Pattern;

/**
 * 登录 Dia 账号：Atlassian SSO。
 *
 * 流程：
 *   1. 主界面填邮箱、点「生成登录链接」→ DiaClient.loginBegin(email) 拿 redirectUrl
 *   2. 本页面用 WebView 打开 redirectUrl
 *   3. 用户登完 Atlassian，浏览器会落到 https://auth.diabrowser.com/sso?state=…&code=…
 *      —— 我们在 WebView 里拦住这个请求（不真的放行），取出整条 URL
 *   4. 把 code/state 交给 DiaClient.loginComplete → 生成新设备 + 换 token → 存账号
 *
 * 注意：这个回调页本身不会消耗 code（拿旧抓包核对过），但拦下来更稳、也不用等页面加载。
 */
public class LoginActivity extends Activity {

    public static final String EXTRA_EMAIL = "email";
    public static final String EXTRA_REDIRECT = "redirect";
    public static final String EXTRA_STATE = "state";

    private static final Pattern CALLBACK = Pattern.compile("^https://auth\\.diabrowser\\.com/sso.*", Pattern.CASE_INSENSITIVE);

    private WebView web;
    private TextView tip;
    private ProgressBar bar;
    private boolean busy;
    private String email, state;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        email = getIntent().getStringExtra(EXTRA_EMAIL);
        state = getIntent().getStringExtra(EXTRA_STATE);
        String redirect = getIntent().getStringExtra(EXTRA_REDIRECT);
        if (email == null) email = "";
        if (state == null) state = "";

        setContentView(buildUi());
        if (redirect == null || redirect.isEmpty()) {
            fail("没有登录链接");
            return;
        }
        web.loadUrl(redirect);
        tip.setText("请在下方登录 Atlassian 账号（邮箱 " + email + "）");
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private ViewGroup buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF101114);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(16), dp(14), dp(16), dp(10));

        tip = new TextView(this);
        tip.setText("正在打开登录页…");
        tip.setTextSize(14);
        tip.setTextColor(0xFFEDEFF3);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        head.addView(tip, tp);

        bar = new ProgressBar(this);
        bar.setIndeterminate(true);
        bar.setVisibility(ViewGroup.GONE);
        head.addView(bar, new LinearLayout.LayoutParams(dp(22), dp(22)));
        root.addView(head);

        web = new WebView(this);
        web.setBackgroundColor(Color.WHITE);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setUserAgentString("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                return handleUrl(req.getUrl().toString());
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return handleUrl(url);
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                if (handleUrl(url)) return;
                tip.setText("登录中…");
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!busy) tip.setText("登录中… 登录完成后会自动跳转");
            }
        });
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    /** 拦到回调就吃掉，取出整条 URL 交给后台换 token。 */
    private boolean handleUrl(String url) {
        if (url == null) return false;
        if (!CALLBACK.matcher(url).matches()) return false;
        if (busy) return true;
        busy = true;
        String cb = url;
        runOnUiThread(() -> {
            tip.setText("登录成功，正在换取凭据…");
            bar.setVisibility(ViewGroup.VISIBLE);
            web.setVisibility(ViewGroup.GONE);
        });
        new Thread(() -> finishLogin(cb)).start();
        return true;
    }

    private void finishLogin(String callbackUrl) {
        try {
            Store store = new Store(this);
            String proxy = Prefs.proxy(this);
            DiaClient client = new DiaClient(store, proxy);
            Store.Account acc = client.loginComplete(email, state, callbackUrl);
            store.add(acc);
            Lg.i("登录成功：" + acc.email + " · 新设备 " + acc.uuid.substring(0, 8) + "…");
            runOnUiThread(() -> {
                bar.setVisibility(ViewGroup.GONE);
                tip.setText("✅ 登录成功：" + acc.email);
                MainActivity.pendingRestart = true;
                setResult(RESULT_OK, new Intent());
                finish();
            });
        } catch (Exception e) {
            Lg.w("登录失败: " + e.getMessage());
            fail("登录失败：" + e.getMessage());
        }
    }

    private void fail(String msg) {
        runOnUiThread(() -> {
            bar.setVisibility(ViewGroup.GONE);
            tip.setText("❌ " + msg);
        });
    }
}
