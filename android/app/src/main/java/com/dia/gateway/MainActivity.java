package com.dia.gateway;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.snackbar.Snackbar;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Dia 本地网关主界面（Material 3）。
 */
public class MainActivity extends AppCompatActivity {

    /** LoginActivity 登录成功后会置位，onResume 中检测并重启网关。 */
    public static volatile boolean pendingRestart = false;

    private static final int REQ_POST_NOTIFICATIONS = 1001;
    private static final int REQ_IMPORT_JSON_FILE = 1002;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Store store;

    // 1. 网关状态卡片
    private View rootContainer;
    private MaterialCardView cardGateway;
    private TextView tvGatewayBadge;
    private TextView tvGatewayMeta;
    private TextView tvGatewayAccountHint;
    private TextView tvGatewayUrl;
    private TextView tvGatewayError;
    private MaterialButton btnToggleGateway;
    private MaterialButton btnRestartGateway;

    // 2. 账号卡片
    private TextView tvAccountCount;
    private TextView tvAccountsEmpty;
    private LinearLayout layoutAccountsList;
    private LinearLayout layoutLoginLoading;
    private TextView tvLoginLoading;
    private MaterialButton btnAddAccount;
    private MaterialButton btnRefreshToken;
    private MaterialButton btnTogglePoll;
    private MaterialButton btnExportAccounts;
    private MaterialButton btnImportAccounts;
    private TextView tvPollHint;

    // 3. 额度卡片
    private TextView tvUsageAccount;
    private MaterialButton btnRefreshUsage;
    private LinearLayout layoutUsageLoading;
    private TextView tvUsageEmpty;
    private TextView tvUsageError;
    private LinearLayout layoutUsageContent;
    private TextView tvUsageTier;
    private TextView tvUsagePercent;
    private LinearProgressIndicator progressUsage;
    private TextView tvUsagePeriodEnd;
    private TextView tvUsageOverallEnd;

    // 4. 使用说明卡片
    private TextView tvGuideBaseUrl;
    private TextView tvGuideApiKey;
    private MaterialButton btnCopyApiKey;
    private ChipGroup chipGroupModels;

    // 5. 设置卡片
    private TextView tvSettingProxy;
    private TextView tvSettingPort;
    private TextView tvSettingApikey;
    private TextView tvSettingsRestartHint;

    // 6. 日志卡片
    private ScrollView scrollLogs;
    private TextView tvLogs;

    // 7. 错误日志卡片
    private ScrollView scrollErrLogs;
    private TextView tvErrLogs;

    // 8. 更新提示
    private LinearLayout updateBanner;
    private TextView tvUpdateMsg;
    private UpdateChecker.Info lastUpdateInfo = null;

    // 状态字段
    private boolean accountBusy = false;
    private boolean usageLoading = false;
    private int usageReqSeq = 0;
    private String lastUsageAccountUuid = null;
    private DiaClient.Usage lastUsage = null;
    private String lastUsageError = null;

    private boolean notifPermRequested = false;
    private boolean pendingStartAfterPerm = false;
    private boolean settingsChangedWhileRunning = false;
    private String lastRenderedLog = null;
    private String lastRenderedErrLog = null;

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) return;
            refreshGatewayCard();
            refreshLogs(false);
            refreshErrorLogs(false);
            handler.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        Brake.init(this);
        store = new Store(this);

        bindViews();
        setupModelChips();
        setupListeners();
    }

    @Override
    protected void onResume() {
        super.onResume();
        store = new Store(this);

        if (pendingRestart) {
            pendingRestart = false;
            lastUsage = null;
            lastUsageError = null;
            lastUsageAccountUuid = null;
            if (GatewayService.isRunning()) {
                doRestartGateway("账号已添加，正在按新配置重启网关…");
            } else {
                snack("账号登录成功");
            }
            if (store.current() != null) {
                fetchCurrentUsage(false);
            }
        } else {
            Store.Account cur = store.current();
            if (cur != null && lastUsageAccountUuid == null && !usageLoading) {
                fetchCurrentUsage(false);
            }
        }

        refreshAllUi();
        checkForUpdates(false);
        handler.removeCallbacks(tickRunnable);
        handler.postDelayed(tickRunnable, 1000L);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tickRunnable);
        super.onPause();
    }

    private void bindViews() {
        rootContainer = findViewById(R.id.root_container);

        // 1. 网关状态
        cardGateway = findViewById(R.id.card_gateway);
        tvGatewayBadge = findViewById(R.id.tv_gateway_badge);
        tvGatewayMeta = findViewById(R.id.tv_gateway_meta);
        tvGatewayAccountHint = findViewById(R.id.tv_gateway_account_hint);
        tvGatewayUrl = findViewById(R.id.tv_gateway_url);
        tvGatewayError = findViewById(R.id.tv_gateway_error);
        btnToggleGateway = findViewById(R.id.btn_toggle_gateway);
        btnRestartGateway = findViewById(R.id.btn_restart_gateway);

        // 2. 账号
        tvAccountCount = findViewById(R.id.tv_account_count);
        tvAccountsEmpty = findViewById(R.id.tv_accounts_empty);
        layoutAccountsList = findViewById(R.id.layout_accounts_list);
        layoutLoginLoading = findViewById(R.id.layout_login_loading);
        tvLoginLoading = findViewById(R.id.tv_login_loading);
        btnAddAccount = findViewById(R.id.btn_add_account);
        btnRefreshToken = findViewById(R.id.btn_refresh_token);
        btnTogglePoll = findViewById(R.id.btn_toggle_poll);
        btnExportAccounts = findViewById(R.id.btn_export_accounts);
        btnImportAccounts = findViewById(R.id.btn_import_accounts);
        tvPollHint = findViewById(R.id.tv_poll_hint);

        // 3. 额度
        tvUsageAccount = findViewById(R.id.tv_usage_account);
        btnRefreshUsage = findViewById(R.id.btn_refresh_usage);
        layoutUsageLoading = findViewById(R.id.layout_usage_loading);
        tvUsageEmpty = findViewById(R.id.tv_usage_empty);
        tvUsageError = findViewById(R.id.tv_usage_error);
        layoutUsageContent = findViewById(R.id.layout_usage_content);
        tvUsageTier = findViewById(R.id.tv_usage_tier);
        tvUsagePercent = findViewById(R.id.tv_usage_percent);
        progressUsage = findViewById(R.id.progress_usage);
        tvUsagePeriodEnd = findViewById(R.id.tv_usage_period_end);
        tvUsageOverallEnd = findViewById(R.id.tv_usage_overall_end);

        // 4. 使用说明
        tvGuideBaseUrl = findViewById(R.id.tv_guide_base_url);
        tvGuideApiKey = findViewById(R.id.tv_guide_api_key);
        btnCopyApiKey = findViewById(R.id.btn_copy_api_key);
        chipGroupModels = findViewById(R.id.chip_group_models);

        // 5. 设置
        tvSettingProxy = findViewById(R.id.tv_setting_proxy);
        tvSettingPort = findViewById(R.id.tv_setting_port);
        tvSettingApikey = findViewById(R.id.tv_setting_apikey);
        tvSettingsRestartHint = findViewById(R.id.tv_settings_restart_hint);

        // 6. 日志
        scrollLogs = findViewById(R.id.scroll_logs);
        tvLogs = findViewById(R.id.tv_logs);

        // 7. 错误日志
        scrollErrLogs = findViewById(R.id.scroll_err_logs);
        tvErrLogs = findViewById(R.id.tv_err_logs);

        // 8. 更新提示
        updateBanner = findViewById(R.id.update_banner);
        tvUpdateMsg = findViewById(R.id.tv_update_msg);
    }

    @SuppressLint("ClickableViewAccessibility")
    private void setupListeners() {
        findViewById(R.id.btn_top_settings).setOnClickListener(v -> showSettingsDialog());
        findViewById(R.id.btn_edit_settings).setOnClickListener(v -> showSettingsDialog());

        findViewById(R.id.btn_copy_gateway_url).setOnClickListener(v -> {
            String url = currentBaseUrl();
            copyToClipboard("Base URL", url, "已复制网关地址：" + url);
        });

        findViewById(R.id.btn_update_open).setOnClickListener(v -> {
            UpdateChecker.Info info = lastUpdateInfo != null ? lastUpdateInfo : UpdateChecker.cached(this);
            String url = (info != null && info.url != null && !info.url.isEmpty()) ? info.url
                    : "https://github.com/" + UpdateChecker.REPO + "/releases/latest";
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
            } catch (Exception e) {
                copyToClipboard("更新地址", url, "已复制更新地址");
            }
        });

        btnToggleGateway.setOnClickListener(v -> {
            if (GatewayService.isRunning()) {
                doStopGateway();
            } else {
                requestStartGateway();
            }
        });

        btnRestartGateway.setOnClickListener(v -> doRestartGateway("正在重启网关服务…"));

        btnAddAccount.setOnClickListener(v -> showAddAccountDialog());
        btnRefreshToken.setOnClickListener(v -> refreshCurrentToken());
        btnTogglePoll.setOnClickListener(v -> togglePoll());
        btnExportAccounts.setOnClickListener(v -> showExportAccountsDialog());
        btnImportAccounts.setOnClickListener(v -> showImportAccountsDialog());

        btnRefreshUsage.setOnClickListener(v -> fetchCurrentUsage(true));

        findViewById(R.id.btn_copy_guide_url).setOnClickListener(v -> {
            String url = currentBaseUrl();
            copyToClipboard("Base URL", url, "已复制 Base URL：" + url);
        });

        btnCopyApiKey.setOnClickListener(v -> {
            String key = Prefs.apiKey(this);
            if (!key.isEmpty()) {
                copyToClipboard("API Key", key, "已复制 API Key");
            }
        });

        findViewById(R.id.btn_copy_logs).setOnClickListener(v -> {
            String logs = Lg.tail();
            if (logs.trim().isEmpty()) {
                snack("暂无可复制的日志");
            } else {
                copyToClipboard("Dia 网关日志", logs, "已复制运行日志");
            }
        });

        findViewById(R.id.btn_clear_logs).setOnClickListener(v -> {
            Lg.clear();
            lastRenderedLog = null;
            lastRenderedErrLog = null;
            refreshLogs(true);
            refreshErrorLogs(true);
            snack("日志已清空");
        });

        findViewById(R.id.btn_copy_err_logs).setOnClickListener(v -> {
            String logs = Lg.errors();
            if (logs.trim().isEmpty()) {
                snack("暂无错误日志");
            } else {
                copyToClipboard("Dia 网关错误日志", logs, "已复制错误日志");
            }
        });

        findViewById(R.id.btn_clear_err_logs).setOnClickListener(v -> {
            Lg.clearErrors();
            lastRenderedErrLog = null;
            refreshErrorLogs(true);
            refreshLogs(true);
            snack("错误日志已清空");
        });

        scrollErrLogs.setOnTouchListener((v, event) -> {
            if (v.getParent() != null) {
                int action = event.getActionMasked();
                boolean disallow = action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL;
                v.getParent().requestDisallowInterceptTouchEvent(disallow);
            }
            return false;
        });

        // 允许日志框在外部 NestedScrollView 内独立顺滑滚动
        scrollLogs.setOnTouchListener((v, event) -> {
            if (v.getParent() != null) {
                int action = event.getActionMasked();
                boolean disallow = action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL;
                v.getParent().requestDisallowInterceptTouchEvent(disallow);
            }
            return false;
        });
    }

    private void setupModelChips() {
        chipGroupModels.removeAllViews();
        int strokePx = dp(1);
        int iconColor = color(R.color.dia_accent_fg);
        for (int i = 0; i < DiaClient.MODEL_IDS.length; i++) {
            final String modelId = DiaClient.MODEL_IDS[i];
            Chip chip = new Chip(this);
            chip.setText(modelId);
            chip.setTypeface(Typeface.MONOSPACE);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            chip.setCheckable(false);
            chip.setClickable(true);
            chip.setEnsureMinTouchTargetSize(false);
            chip.setChipBackgroundColorResource(R.color.dia_subtle_bg);
            chip.setChipStrokeColorResource(R.color.dia_card_stroke);
            chip.setChipStrokeWidth(strokePx);
            chip.setChipIconResource(R.drawable.ic_copy);
            chip.setChipIconSize(dp(14));
            chip.setChipIconTint(ColorStateList.valueOf(iconColor));
            chip.setOnClickListener(v -> copyToClipboard("模型名", modelId, "已复制模型名：" + modelId));
            chipGroupModels.addView(chip);
        }
    }

    private void refreshAllUi() {
        refreshGatewayCard();
        refreshAccountsCard();
        renderUsageCard();
        refreshGuideAndSettingsCards();
        refreshLogs(true);
        refreshErrorLogs(true);
    }

    // ==================== 1. 网关控制与状态 ====================

    private void requestStartGateway() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED && !notifPermRequested) {
                notifPermRequested = true;
                pendingStartAfterPerm = true;
                ActivityCompat.requestPermissions(
                        this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        REQ_POST_NOTIFICATIONS
                );
                return;
            }
        }
        doStartGateway();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (!granted) {
                Lg.w("未授予通知权限，前台服务通知可能被系统隐藏");
            }
            if (pendingStartAfterPerm) {
                pendingStartAfterPerm = false;
                doStartGateway();
            }
        }
    }

    private void doStartGateway() {
        settingsChangedWhileRunning = false;
        Intent it = new Intent(this, GatewayService.class).setAction(GatewayService.ACTION_START);
        startForegroundService(it);
        snack("正在启动网关服务…");
        scheduleQuickGatewayRefresh();
    }

    private void doStopGateway() {
        settingsChangedWhileRunning = false;
        Intent it = new Intent(this, GatewayService.class).setAction(GatewayService.ACTION_STOP);
        startService(it);
        snack("网关服务已停止");
        scheduleQuickGatewayRefresh();
    }

    private void doRestartGateway(String message) {
        settingsChangedWhileRunning = false;
        startService(new Intent(this, GatewayService.class).setAction(GatewayService.ACTION_STOP));
        refreshGatewayCard();
        if (message != null && !message.isEmpty()) {
            snack(message);
        }
        handler.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            startForegroundService(new Intent(this, GatewayService.class).setAction(GatewayService.ACTION_START));
            scheduleQuickGatewayRefresh();
        }, 220L);
    }

    private void scheduleQuickGatewayRefresh() {
        long[] delays = {120L, 320L, 650L};
        for (long d : delays) {
            handler.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    refreshGatewayCard();
                    refreshGuideAndSettingsCards();
                    refreshLogs(false);
                }
            }, d);
        }
    }

    private int activePort() {
        Gateway gw = GatewayService.gateway();
        if (GatewayService.isRunning() && gw != null) {
            return gw.port();
        }
        return Prefs.port(this);
    }

    private String currentBaseUrl() {
        return "http://127.0.0.1:" + activePort() + "/v1";
    }

    private void refreshGatewayCard() {
        boolean running = GatewayService.isRunning();
        String lastErr = GatewayService.lastError();
        boolean hasError = !running && lastErr != null && !lastErr.isEmpty();

        int port = activePort();
        String proxy = Prefs.proxy(this);
        tvGatewayUrl.setText("http://127.0.0.1:" + port + "/v1");

        if (running) {
            cardGateway.setCardBackgroundColor(color(R.color.dia_running_card_bg));
            cardGateway.setStrokeColor(color(R.color.dia_running_card_stroke));

            tvGatewayBadge.setText(R.string.status_running);
            tvGatewayBadge.setTextColor(color(R.color.dia_running_fg));
            tvGatewayBadge.setBackground(makePillDrawable(color(R.color.dia_running_badge_bg)));

            tvGatewayMeta.setText("监听 0.0.0.0:" + port + (proxy.isEmpty() ? " · 上游直连" : " · 代理 " + proxy));
            tvGatewayError.setVisibility(View.GONE);

            btnToggleGateway.setText(R.string.action_stop_gateway);
            btnToggleGateway.setIconResource(R.drawable.ic_stop);
            btnToggleGateway.setBackgroundTintList(ColorStateList.valueOf(color(R.color.dia_stop_btn_bg)));
            int stopFg = color(R.color.dia_stop_btn_fg);
            btnToggleGateway.setTextColor(stopFg);
            btnToggleGateway.setIconTint(ColorStateList.valueOf(stopFg));

            btnRestartGateway.setVisibility(View.VISIBLE);
        } else if (hasError) {
            cardGateway.setCardBackgroundColor(color(R.color.dia_error_card_bg));
            cardGateway.setStrokeColor(color(R.color.dia_error_card_stroke));

            tvGatewayBadge.setText(R.string.status_error);
            tvGatewayBadge.setTextColor(color(R.color.dia_error_fg));
            tvGatewayBadge.setBackground(makePillDrawable(color(R.color.dia_error_badge_bg)));

            tvGatewayMeta.setText("端口 " + Prefs.port(this) + (proxy.isEmpty() ? " · 上游直连" : " · 代理 " + proxy));
            tvGatewayError.setVisibility(View.VISIBLE);
            tvGatewayError.setText(lastErr);

            btnToggleGateway.setText(R.string.action_start_gateway);
            btnToggleGateway.setIconResource(R.drawable.ic_play);
            btnToggleGateway.setBackgroundTintList(ColorStateList.valueOf(color(R.color.dia_start_btn_bg)));
            int startFg = color(R.color.dia_start_btn_fg);
            btnToggleGateway.setTextColor(startFg);
            btnToggleGateway.setIconTint(ColorStateList.valueOf(startFg));

            btnRestartGateway.setVisibility(View.GONE);
        } else {
            cardGateway.setCardBackgroundColor(color(R.color.dia_stopped_card_bg));
            cardGateway.setStrokeColor(color(R.color.dia_stopped_card_stroke));

            tvGatewayBadge.setText(R.string.status_stopped);
            tvGatewayBadge.setTextColor(color(R.color.dia_stopped_fg));
            tvGatewayBadge.setBackground(makePillDrawable(color(R.color.dia_stopped_badge_bg)));

            tvGatewayMeta.setText("配置端口 " + Prefs.port(this) + (proxy.isEmpty() ? " · 上游直连" : " · 代理 " + proxy));
            tvGatewayError.setVisibility(View.GONE);

            btnToggleGateway.setText(R.string.action_start_gateway);
            btnToggleGateway.setIconResource(R.drawable.ic_play);
            btnToggleGateway.setBackgroundTintList(ColorStateList.valueOf(color(R.color.dia_start_btn_bg)));
            int startFg = color(R.color.dia_start_btn_fg);
            btnToggleGateway.setTextColor(startFg);
            btnToggleGateway.setIconTint(ColorStateList.valueOf(startFg));

            btnRestartGateway.setVisibility(View.GONE);
        }

        Store.Account cur = store.current();
        if (cur == null) {
            tvGatewayAccountHint.setText("当前账号：尚未登录（请先在下方添加 Dia 账号）");
        } else {
            tvGatewayAccountHint.setText("当前账号：" + displayEmail(cur) + " · 设备 " + shortUuid(cur.uuid));
        }
    }

    // ==================== 2. 账号管理 ====================

    private void refreshAccountsCard() {
        List<Store.Account> accounts = store.accounts();
        int curIndex = store.currentIndex();

        tvAccountCount.setText(accounts.size() + " 个账号");
        btnAddAccount.setEnabled(!accountBusy);
        btnRefreshToken.setEnabled(!accountBusy && store.current() != null);
        btnTogglePoll.setEnabled(!accountBusy && !accounts.isEmpty());
        btnExportAccounts.setEnabled(!accountBusy && !accounts.isEmpty());
        btnImportAccounts.setEnabled(!accountBusy);
        updatePollUi();

        if (accounts.isEmpty()) {
            tvAccountsEmpty.setVisibility(View.VISIBLE);
            layoutAccountsList.setVisibility(View.GONE);
            layoutAccountsList.removeAllViews();
            return;
        }

        tvAccountsEmpty.setVisibility(View.GONE);
        layoutAccountsList.setVisibility(View.VISIBLE);
        layoutAccountsList.removeAllViews();

        LayoutInflater inflater = LayoutInflater.from(this);
        long nowMs = System.currentTimeMillis();

        for (int i = 0; i < accounts.size(); i++) {
            final int index = i;
            final Store.Account acc = accounts.get(i);
            final boolean isCurrent = (i == curIndex);

            View row = inflater.inflate(R.layout.item_account, layoutAccountsList, false);
            MaterialCardView rowCard = row.findViewById(R.id.card_account_item);
            TextView tvEmail = row.findViewById(R.id.tv_acc_email);
            TextView tvCurrentTag = row.findViewById(R.id.tv_acc_current_tag);
            TextView tvUuid = row.findViewById(R.id.tv_acc_uuid);
            TextView tvTokenStatus = row.findViewById(R.id.tv_acc_token_status);
            MaterialButton btnSetCurrent = row.findViewById(R.id.btn_acc_set_current);
            MaterialButton btnDelete = row.findViewById(R.id.btn_acc_delete);

            if (isCurrent) {
                rowCard.setStrokeColor(color(R.color.dia_accent_fg));
                rowCard.setStrokeWidth(dp(2));
            } else {
                rowCard.setStrokeColor(color(R.color.dia_card_stroke));
                rowCard.setStrokeWidth(dp(1));
            }

            tvEmail.setText(displayEmail(acc));
            tvCurrentTag.setVisibility(isCurrent ? View.VISIBLE : View.GONE);
            tvUuid.setText("UUID " + shortUuid(acc.uuid));

            long expMs = Store.expFromToken(acc.token);
            if (acc.token == null || acc.token.isEmpty()) {
                tvTokenStatus.setText(acc.hasRefresh() ? "无 Token（可续期）" : "无 Token");
                tvTokenStatus.setTextColor(color(R.color.dia_error_fg));
            } else if (expMs <= 0L) {
                tvTokenStatus.setText("Token 状态未知");
            } else if (nowMs >= expMs) {
                tvTokenStatus.setText(acc.hasRefresh() ? "Token 已过期（可续期）" : "Token 已过期");
                tvTokenStatus.setTextColor(color(R.color.dia_error_fg));
            } else {
                tvTokenStatus.setText("Token 有效（至 " + formatShortTime(expMs) + "）");
                tvTokenStatus.setTextColor(color(R.color.dia_running_fg));
            }

            if (isCurrent) {
                btnSetCurrent.setText(R.string.action_is_current);
                btnSetCurrent.setEnabled(false);
            } else {
                btnSetCurrent.setText(R.string.action_set_current);
                btnSetCurrent.setEnabled(!accountBusy);
                btnSetCurrent.setOnClickListener(v -> {
                    store.setCurrent(index);
                    Store svcStore = GatewayService.store();
                    if (GatewayService.isRunning() && svcStore != null) {
                        svcStore.setCurrent(index);
                    }
                    lastUsage = null;
                    lastUsageError = null;
                    lastUsageAccountUuid = null;
                    refreshGatewayCard();
                    refreshAccountsCard();
                    renderUsageCard();
                    fetchCurrentUsage(false);
                    snack("已切换当前账号：" + displayEmail(acc));
                });
            }

            btnDelete.setEnabled(!accountBusy);
            btnDelete.setOnClickListener(v -> confirmDeleteAccount(index, acc));

            layoutAccountsList.addView(row);
        }
    }

    private void confirmDeleteAccount(int index, Store.Account acc) {
        String label = displayEmail(acc) + " (" + shortUuid(acc.uuid) + ")";
        new MaterialAlertDialogBuilder(this)
                .setTitle("删除账号")
                .setMessage("确定要移除账号 " + label + " 吗？此操作无法撤销。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> {
                    store.remove(index);
                    Store svcStore = GatewayService.store();
                    if (GatewayService.isRunning() && svcStore != null) {
                        svcStore.remove(index);
                    }
                    if (acc.uuid.equals(lastUsageAccountUuid)) {
                        usageReqSeq++;
                        usageLoading = false;
                        lastUsage = null;
                        lastUsageError = null;
                        lastUsageAccountUuid = null;
                    }
                    refreshGatewayCard();
                    refreshAccountsCard();
                    renderUsageCard();
                    if (store.current() != null && lastUsageAccountUuid == null) {
                        fetchCurrentUsage(false);
                    }
                    snack("已删除账号：" + displayEmail(acc));
                })
                .show();
    }

    private void showAddAccountDialog() {
        View view = LayoutInflater.from(this).inflate(R.layout.dialog_add_account, null);
        TextInputLayout tilEmail = view.findViewById(R.id.til_email);
        TextInputEditText etEmail = view.findViewById(R.id.et_email);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("添加 Dia 账号")
                .setView(view)
                .setNegativeButton("取消", null)
                .setPositiveButton("获取登录链接", null)
                .create();

        dialog.setOnShowListener(dlg -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String email = etEmail.getText() == null ? "" : etEmail.getText().toString().trim();
            if (email.isEmpty() || !email.contains("@")) {
                tilEmail.setError("请输入有效的 Dia 邮箱地址");
                return;
            }
            tilEmail.setError(null);
            dialog.dismiss();
            startLoginBegin(email);
        }));

        dialog.show();
    }

    private void startLoginBegin(String email) {
        setAccountLoading(true, "正在请求 " + email + " 的 SSO 登录链接…");
        final String proxy = Prefs.proxy(this);
        new Thread(() -> {
            try {
                DiaClient client = new DiaClient(store, proxy);
                DiaClient.LoginBegin lb = client.loginBegin(email);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setAccountLoading(false, "");
                    Intent it = new Intent(MainActivity.this, LoginActivity.class);
                    it.putExtra(LoginActivity.EXTRA_EMAIL, email);
                    it.putExtra(LoginActivity.EXTRA_REDIRECT, lb.redirectUrl);
                    it.putExtra(LoginActivity.EXTRA_STATE, lb.state);
                    startActivity(it);
                });
            } catch (Exception e) {
                String msg = errText(e);
                Lg.w("loginBegin 失败: " + msg);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setAccountLoading(false, "");
                    MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(MainActivity.this)
                            .setTitle("获取登录链接失败")
                            .setMessage(msg)
                            .setPositiveButton("确定", null);
                    if (Brake.isLoginBlocked()) {
                        b.setNeutralButton("我已换节点/网络，清除冷却", (d, w) -> {
                            Brake.clear();
                            snack("已清除风控冷却，可重新获取登录链接");
                        });
                    }
                    b.show();
                });
            }
        }, "dia-login-begin").start();
    }

    private void refreshCurrentToken() {
        final Store.Account cur = store.current();
        if (cur == null) {
            snack("请先添加 Dia 账号");
            return;
        }
        if (!cur.hasRefresh()) {
            snack("该账号没有 refreshToken，无法续期，请重新登录");
            return;
        }
        setAccountLoading(true, "正在刷新 " + displayEmail(cur) + " 的 Token…");
        final String proxy = Prefs.proxy(this);
        new Thread(() -> {
            try {
                DiaClient client = new DiaClient(store, proxy);
                client.refresh(cur);
                syncAccountToRunningGateway(cur);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setAccountLoading(false, "");
                    refreshAccountsCard();
                    refreshGatewayCard();
                    snack("Token 已刷新：" + displayEmail(cur));
                });
            } catch (Exception e) {
                String msg = errText(e);
                Lg.w("刷新 Token 失败: " + msg);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setAccountLoading(false, "");
                    refreshAccountsCard();
                    snack("刷新失败：" + msg);
                });
            }
        }, "dia-refresh-token").start();
    }

    private void setAccountLoading(boolean loading, String text) {
        accountBusy = loading;
        if (loading) {
            tvLoginLoading.setText(text);
            layoutLoginLoading.setVisibility(View.VISIBLE);
        } else {
            layoutLoginLoading.setVisibility(View.GONE);
        }
        btnAddAccount.setEnabled(!loading);
        btnImportAccounts.setEnabled(!loading);
        btnRefreshToken.setEnabled(!loading && store.current() != null);
    }

    private void updatePollUi() {
        boolean poll = store.isPoll();
        btnTogglePoll.setText(poll ? "账号轮询：已开启" : "账号轮询：已关闭");
        tvPollHint.setText(poll ? "每次请求按顺序轮流使用所有账号" : "所有请求只使用「当前」账号");
    }

    private void togglePoll() {
        boolean next = !store.isPoll();
        store.setPoll(next);
        Store svcStore = GatewayService.store();
        if (GatewayService.isRunning() && svcStore != null) {
            svcStore.setPoll(next);
        }
        updatePollUi();
        snack(next ? "已开启账号轮询：请求将轮流使用所有账号" : "已关闭账号轮询：只使用当前账号");
    }

    private String buildAccountsJson() {
        JSONObject root = new JSONObject();
        try {
            root.put("current", store.currentIndex());
            root.put("poll", store.isPoll());
            JSONArray arr = new JSONArray();
            for (Store.Account a : store.accounts()) arr.put(a.toJson());
            root.put("accounts", arr);
        } catch (Exception ignored) {}
        try { return root.toString(2); } catch (Exception e) { return root.toString(); }
    }

    private void showImportAccountsDialog() {
        View view = LayoutInflater.from(this).inflate(R.layout.dialog_import_accounts, null);
        TextInputLayout tilJson = view.findViewById(R.id.til_import_json);
        TextInputEditText etJson = view.findViewById(R.id.et_import_json);
        MaterialButton btnPaste = view.findViewById(R.id.btn_import_paste);
        MaterialButton btnFile = view.findViewById(R.id.btn_import_file);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("导入账号 JSON")
                .setView(view)
                .setNegativeButton("取消", null)
                .setPositiveButton("导入", null)
                .create();

        dialog.setOnShowListener(dlg -> {
            btnPaste.setOnClickListener(v -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null && cm.hasPrimaryClip()) {
                        ClipData cd = cm.getPrimaryClip();
                        if (cd != null && cd.getItemCount() > 0) {
                            CharSequence t = cd.getItemAt(0).coerceToText(this);
                            if (t != null && t.length() > 0) {
                                etJson.setText(t.toString().trim());
                                tilJson.setError(null);
                                snack("已粘贴剪贴板内容");
                                return;
                            }
                        }
                    }
                    snack("剪贴板里没有文本");
                } catch (Exception e) {
                    snack("读取剪贴板失败：" + e.getMessage());
                }
            });
            btnFile.setOnClickListener(v -> {
                try {
                    Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    it.addCategory(Intent.CATEGORY_OPENABLE);
                    it.setType("*/*");
                    it.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain", "*/*"});
                    startActivityForResult(it, REQ_IMPORT_JSON_FILE);
                    pendingImportDialog = dialog;
                } catch (Exception e) {
                    snack("打不开文件选择器：" + e.getMessage());
                }
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String raw = etJson.getText() == null ? "" : etJson.getText().toString().trim();
                if (raw.isEmpty()) {
                    tilJson.setError("请先粘贴或选择账号 JSON");
                    return;
                }
                tilJson.setError(null);
                try {
                    int added = store.importJson(raw);
                    if (added <= 0) {
                        tilJson.setError("没有可导入的新账号（字段需要 uuid / sk_hex / pk_hex / token 或 refreshToken；重复 uuid 会跳过）");
                        return;
                    }
                    dialog.dismiss();
                    afterAccountsImported(added);
                } catch (Exception e) {
                    tilJson.setError(e.getMessage());
                }
            });
        });
        dialog.show();
    }

    private AlertDialog pendingImportDialog;

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMPORT_JSON_FILE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                String text = new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                if (pendingImportDialog != null && pendingImportDialog.isShowing()) {
                    TextInputEditText etJson = pendingImportDialog.findViewById(R.id.et_import_json);
                    TextInputLayout tilJson = pendingImportDialog.findViewById(R.id.til_import_json);
                    if (etJson != null) etJson.setText(text.trim());
                    if (tilJson != null) tilJson.setError(null);
                    snack("已读取文件，点「导入」确认");
                }
            } catch (Exception e) {
                snack("读取文件失败：" + e.getMessage());
            }
        }
    }

    private void afterAccountsImported(int added) {
        Store svcStore = GatewayService.store();
        if (GatewayService.isRunning() && svcStore != null) {
            doRestartGateway("已导入 " + added + " 个账号，正在重启网关…");
        } else {
            snack("已导入 " + added + " 个账号");
        }
        lastUsage = null;
        lastUsageError = null;
        lastUsageAccountUuid = null;
        refreshGatewayCard();
        refreshAccountsCard();
        renderUsageCard();
        if (store.current() != null) fetchCurrentUsage(false);
    }

    private void showExportAccountsDialog() {
        List<Store.Account> accounts = store.accounts();
        if (accounts.isEmpty()) { snack("暂无账号可导出"); return; }
        final String out = buildAccountsJson();
        TextView tv = new TextView(this);
        tv.setText(out);
        tv.setTextIsSelectable(true);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTextColor(color(R.color.dia_log_fg));
        int pad = dp(14);
        tv.setPadding(pad, pad, pad, pad);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(color(R.color.dia_log_bg));
        sv.addView(tv);
        sv.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(340)));
        new MaterialAlertDialogBuilder(this)
                .setTitle("导出账号 JSON")
                .setView(sv)
                .setPositiveButton("复制", (d, w) -> copyToClipboard("账号 JSON", out, "已复制账号 JSON 到剪贴板"))
                .setNeutralButton("分享", (d, w) -> shareText("Dia 账号 JSON", out))
                .setNegativeButton("关闭", null)
                .show();
    }

    private void shareText(String title, String text) {
        try {
            Intent it = new Intent(Intent.ACTION_SEND);
            it.setType("text/plain");
            it.putExtra(Intent.EXTRA_SUBJECT, title);
            it.putExtra(Intent.EXTRA_TEXT, text);
            startActivity(Intent.createChooser(it, title));
        } catch (Exception e) {
            copyToClipboard(title, text, "已复制到剪贴板");
        }
    }

    private void syncAccountToRunningGateway(Store.Account updated) {
        Store svcStore = GatewayService.store();
        if (!GatewayService.isRunning() || svcStore == null || updated == null) return;
        for (Store.Account a : svcStore.accounts()) {
            if (a.uuid.equals(updated.uuid)) {
                a.token = updated.token;
                a.refreshToken = updated.refreshToken;
                a.userID = updated.userID;
                a.email = updated.email;
                svcStore.update(a);
                break;
            }
        }
    }

    // ==================== 3. 额度查询与展示 ====================

    private void fetchCurrentUsage(boolean userInitiated) {
        final Store.Account acc = store.current();
        if (acc == null) {
            usageLoading = false;
            lastUsage = null;
            lastUsageError = null;
            lastUsageAccountUuid = null;
            renderUsageCard();
            if (userInitiated) {
                snack("请先添加 Dia 账号");
            }
            return;
        }

        final int reqId = ++usageReqSeq;
        usageLoading = true;
        renderUsageCard();

        final String proxy = Prefs.proxy(this);
        new Thread(() -> {
            try {
                DiaClient client = new DiaClient(store, proxy);
                DiaClient.Usage u = client.fetchUsage(acc);
                syncAccountToRunningGateway(acc);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || reqId != usageReqSeq) return;
                    usageLoading = false;
                    lastUsageAccountUuid = acc.uuid;
                    if (u != null && u.ok) {
                        lastUsage = u;
                        lastUsageError = null;
                        if (userInitiated) {
                            snack("额度信息已更新");
                        }
                    } else {
                        lastUsage = null;
                        lastUsageError = (u != null && u.error != null && !u.error.isEmpty())
                                ? u.error : "未获取到额度信息";
                    }
                    refreshAccountsCard();
                    renderUsageCard();
                });
            } catch (Exception e) {
                final String msg = errText(e);
                Lg.w("查询额度失败: " + msg);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || reqId != usageReqSeq) return;
                    usageLoading = false;
                    lastUsageAccountUuid = acc.uuid;
                    lastUsage = null;
                    lastUsageError = msg;
                    renderUsageCard();
                });
            }
        }, "dia-fetch-usage").start();
    }

    private void renderUsageCard() {
        Store.Account cur = store.current();
        if (cur == null) {
            tvUsageAccount.setVisibility(View.GONE);
            btnRefreshUsage.setEnabled(false);
            layoutUsageLoading.setVisibility(View.GONE);
            layoutUsageContent.setVisibility(View.GONE);
            tvUsageError.setVisibility(View.GONE);
            tvUsageEmpty.setVisibility(View.VISIBLE);
            tvUsageEmpty.setText(R.string.usage_no_account);
            return;
        }

        tvUsageAccount.setVisibility(View.VISIBLE);
        tvUsageAccount.setText(displayEmail(cur));
        btnRefreshUsage.setEnabled(!usageLoading);

        if (usageLoading) {
            layoutUsageLoading.setVisibility(View.VISIBLE);
            tvUsageEmpty.setVisibility(View.GONE);
            tvUsageError.setVisibility(View.GONE);
            layoutUsageContent.setVisibility(View.GONE);
            return;
        }

        layoutUsageLoading.setVisibility(View.GONE);

        if (lastUsageError != null && !lastUsageError.isEmpty()) {
            tvUsageError.setVisibility(View.VISIBLE);
            tvUsageError.setText("获取额度失败：" + lastUsageError);
            tvUsageEmpty.setVisibility(View.GONE);
            layoutUsageContent.setVisibility(View.GONE);
            return;
        }

        if (lastUsage == null) {
            tvUsageEmpty.setVisibility(View.VISIBLE);
            tvUsageEmpty.setText(R.string.usage_not_loaded);
            tvUsageError.setVisibility(View.GONE);
            layoutUsageContent.setVisibility(View.GONE);
            return;
        }

        tvUsageEmpty.setVisibility(View.GONE);
        tvUsageError.setVisibility(View.GONE);
        layoutUsageContent.setVisibility(View.VISIBLE);

        String tier = (lastUsage.tier == null || lastUsage.tier.isEmpty())
                ? "无试用限制 / 未知计划" : lastUsage.tier;
        tvUsageTier.setText(tier);

        int limit = lastUsage.limitPercent > 0 ? lastUsage.limitPercent : 100;
        progressUsage.setMax(limit);

        if (lastUsage.usedPercent >= 0) {
            int clamped = Math.max(0, Math.min(lastUsage.usedPercent, limit));
            progressUsage.setProgress(clamped);
            tvUsagePercent.setText("已用 " + lastUsage.usedPercent + "% / " + limit + "%");

            int ratio = (lastUsage.usedPercent * 100) / Math.max(1, limit);
            int barColor;
            if (ratio >= 90) {
                barColor = color(R.color.dia_error_fg);
            } else if (ratio >= 75) {
                barColor = color(R.color.dia_warning_fg);
            } else {
                barColor = color(R.color.dia_start_btn_bg);
            }
            progressUsage.setIndicatorColor(barColor);
        } else {
            progressUsage.setProgress(0);
            progressUsage.setIndicatorColor(color(R.color.dia_start_btn_bg));
            tvUsagePercent.setText("未返回用量明细");
        }

        tvUsagePeriodEnd.setText(formatEpochSeconds(lastUsage.periodEndsAt));
        tvUsageOverallEnd.setText(formatEpochSeconds(lastUsage.overallEndsAt));
    }

    // ==================== 4 & 5. 使用说明与设置 ====================

    private void refreshGuideAndSettingsCards() {
        String baseUrl = currentBaseUrl();
        String apiKey = Prefs.apiKey(this);
        String proxy = Prefs.proxy(this);
        int port = Prefs.port(this);

        tvGuideBaseUrl.setText(baseUrl);
        if (apiKey.isEmpty()) {
            tvGuideApiKey.setText(R.string.api_key_not_set);
            btnCopyApiKey.setVisibility(View.GONE);
        } else {
            tvGuideApiKey.setText(apiKey);
            btnCopyApiKey.setVisibility(View.VISIBLE);
        }

        tvSettingProxy.setText(proxy.isEmpty() ? getString(R.string.proxy_direct) : proxy);
        tvSettingPort.setText(String.valueOf(port));
        tvSettingApikey.setText(apiKey.isEmpty() ? getString(R.string.api_key_not_set) : apiKey);

        boolean portDiff = GatewayService.isRunning()
                && GatewayService.gateway() != null
                && GatewayService.gateway().port() != port;
        boolean showRestartHint = GatewayService.isRunning() && (settingsChangedWhileRunning || portDiff);
        tvSettingsRestartHint.setVisibility(showRestartHint ? View.VISIBLE : View.GONE);
    }

    private void showSettingsDialog() {
        View view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null);
        TextInputEditText etProxy = view.findViewById(R.id.et_proxy);
        TextInputLayout tilProxy = view.findViewById(R.id.til_proxy);
        TextInputLayout tilPort = view.findViewById(R.id.til_port);
        TextInputEditText etPort = view.findViewById(R.id.et_port);
        TextInputEditText etApiKey = view.findViewById(R.id.et_api_key);
        MaterialButton btnDefaultProxy = view.findViewById(R.id.btn_preset_default_proxy);
        MaterialButton btnDirect = view.findViewById(R.id.btn_preset_direct);

        etProxy.setText(Prefs.proxy(this));
        etPort.setText(String.valueOf(Prefs.port(this)));
        etApiKey.setText(Prefs.apiKey(this));

        btnDefaultProxy.setOnClickListener(v -> etProxy.setText(Gateway.DEFAULT_PROXY));
        btnDirect.setOnClickListener(v -> etProxy.setText(""));

        final boolean running = GatewayService.isRunning();
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this)
                .setTitle("修改网关设置")
                .setView(view)
                .setNegativeButton("取消", null);

        if (running) {
            builder.setPositiveButton("保存并重启", null);
            builder.setNeutralButton("仅保存", null);
        } else {
            builder.setPositiveButton("保存", null);
        }

        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(dlg -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                if (!applySettingsFromDialog(etProxy, tilProxy, tilPort, etPort, etApiKey)) return;
                dialog.dismiss();
                if (GatewayService.isRunning()) {
                    doRestartGateway("设置已保存，正在重启网关…");
                } else {
                    refreshAllUi();
                    snack("设置已保存，启动网关后生效");
                }
            });

            if (running) {
                View neutralBtn = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
                if (neutralBtn != null) {
                    neutralBtn.setOnClickListener(v -> {
                        if (!applySettingsFromDialog(etProxy, tilProxy, tilPort, etPort, etApiKey)) return;
                        settingsChangedWhileRunning = true;
                        dialog.dismiss();
                        refreshAllUi();
                        Snackbar.make(rootContainer, "设置已保存，需重启网关后生效", Snackbar.LENGTH_LONG)
                                .setAction("立即重启", act -> doRestartGateway("正在重启网关…"))
                                .show();
                    });
                }
            }
        });

        dialog.show();
    }

    private boolean applySettingsFromDialog(
            TextInputEditText etProxy,
            TextInputLayout tilProxy,
            TextInputLayout tilPort,
            TextInputEditText etPort,
            TextInputEditText etApiKey
    ) {
        String portStr = etPort.getText() == null ? "" : etPort.getText().toString().trim();
        int port;
        try {
            port = Integer.parseInt(portStr);
        } catch (NumberFormatException e) {
            tilPort.setError("请输入有效的数字端口号");
            return false;
        }
        if (port < 1 || port > 65535) {
            tilPort.setError("端口范围必须在 1 - 65535 之间");
            return false;
        }
        tilPort.setError(null);

        String proxyRaw = etProxy.getText() == null ? "" : etProxy.getText().toString().trim();
        String proxy;
        try {
            proxy = RawHttp.normalizeProxy(proxyRaw);
            RawHttp.parseProxy(proxy);
        } catch (Exception e) {
            tilProxy.setError(e.getMessage());
            return false;
        }
        tilProxy.setError(null);
        String apiKey = etApiKey.getText() == null ? "" : etApiKey.getText().toString().trim();

        Prefs.setProxy(this, proxy);
        Prefs.setPort(this, port);
        Prefs.setApiKey(this, apiKey);
        return true;
    }

    // ==================== 6. 日志区 ====================

    private void refreshLogs(boolean force) {
        String raw = Lg.tail();
        if (!force && raw.equals(lastRenderedLog)) {
            return;
        }
        lastRenderedLog = raw;
        if (raw.isEmpty()) {
            tvLogs.setText(R.string.logs_empty);
        } else {
            String text = raw.endsWith("\n") ? raw.substring(0, raw.length() - 1) : raw;
            tvLogs.setText(text);
            scrollLogs.post(() -> scrollLogs.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void refreshErrorLogs(boolean force) {
        String raw = Lg.errors();
        if (!force && raw.equals(lastRenderedErrLog)) {
            return;
        }
        lastRenderedErrLog = raw;
        if (raw.isEmpty()) {
            tvErrLogs.setText(R.string.err_logs_empty);
        } else {
            String text = raw.endsWith("\n") ? raw.substring(0, raw.length() - 1) : raw;
            tvErrLogs.setText(text);
            scrollErrLogs.post(() -> scrollErrLogs.fullScroll(View.FOCUS_DOWN));
        }
    }

    // ==================== 8. 自动检查更新 ====================

    private void checkForUpdates(boolean force) {
        if (!force) {
            UpdateChecker.Info cached = UpdateChecker.cached(this);
            if (cached.ok) renderUpdateBanner(cached);
            long at = getSharedPreferences("dia-update", MODE_PRIVATE).getLong("at", 0);
            if (System.currentTimeMillis() - at < 6 * 3600 * 1000L) return;
        }
        new Thread(() -> {
            UpdateChecker.Info info = UpdateChecker.check();
            if (!info.ok) return;
            UpdateChecker.save(this, info);
            runOnUiThread(() -> { if (!isFinishing() && !isDestroyed()) renderUpdateBanner(info); });
        }, "dia-update-check").start();
    }

    private void renderUpdateBanner(UpdateChecker.Info info) {
        lastUpdateInfo = info;
        if (info != null && info.hasUpdate) {
            updateBanner.setVisibility(View.VISIBLE);
            tvUpdateMsg.setText("发现新版本 v" + info.latest + "（当前 v" + info.current + "）");
        } else {
            updateBanner.setVisibility(View.GONE);
        }
    }

    // ==================== 辅助工具 ====================

    private GradientDrawable makePillDrawable(int bgColor) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setCornerRadius(dp(999));
        gd.setColor(bgColor);
        return gd;
    }

    private int color(int resId) {
        return ContextCompat.getColor(this, resId);
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                getResources().getDisplayMetrics()
        );
    }

    private void copyToClipboard(String label, String text, String toastMsg) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            snack(toastMsg);
        }
    }

    private void snack(String msg) {
        if (rootContainer != null) {
            Snackbar.make(rootContainer, msg, Snackbar.LENGTH_SHORT).show();
        }
    }

    private static String displayEmail(Store.Account acc) {
        if (acc == null) return "未知账号";
        if (acc.email != null && !acc.email.isEmpty()) return acc.email;
        String fromJwt = Store.emailFromToken(acc.token);
        if (!fromJwt.isEmpty()) return fromJwt;
        return "未知邮箱";
    }

    private static String shortUuid(String uuid) {
        if (uuid == null || uuid.isEmpty()) return "--------";
        return uuid.length() <= 8 ? uuid : uuid.substring(0, 8);
    }

    private static String formatEpochSeconds(long epochSeconds) {
        if (epochSeconds <= 0L) return "—";
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault());
        return sdf.format(new Date(epochSeconds * 1000L));
    }

    private static String formatShortTime(long epochMillis) {
        if (epochMillis <= 0L) return "—";
        SimpleDateFormat sdf = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
        return sdf.format(new Date(epochMillis));
    }

    private static String errText(Exception e) {
        if (e == null) return "未知错误";
        String m = e.getMessage();
        return (m != null && !m.trim().isEmpty()) ? m.trim() : e.toString();
    }
}
