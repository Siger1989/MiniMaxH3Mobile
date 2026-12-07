package com.siger.minimaxh3;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final String PREFS_NAME = "h3_mobile_prefs";
    private static final String KEY_SCHEMA_VER = "prefs_schema_version";
    private static final int PREFS_SCHEMA_VERSION = 5;
    private static final String KEY_SERVER_URL = "server_url";
    private static final String KEY_ACCESS_PIN = "access_pin";
    private static final String KEY_COLAB_URL = "colab_url";
    private static final String KEY_ACTIVE_TASK = "active_task_id";
    private static final String KEY_LOCAL_HISTORY = "local_history_json";

    private static final String DEFAULT_SERVER_URL = "https://prince-specialized-regarding-except.trycloudflare.com";
    private static final String DEFAULT_PIN = "h3-8888";
    private static final String DEFAULT_COLAB_URL = "https://colab.research.google.com/drive/1xiyiyE5LpsIrRH9P8_1-a8htozTnPDGS";

    private static final int REQ_PICK_FIRST = 1001;
    private static final int REQ_PICK_LAST = 1002;
    private static final int REQ_WRITE_PERM = 2001;

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;

    // UI refs
    private TextView tvStatus;
    private Button btnGpuModel;
    private Button btnOpenColab;
    private Button btnSettings;
    private LinearLayout bannerClipboard;
    private TextView tvClipboardMsg;
    private Button btnApplyClipboard;
    private LinearLayout cardQuickGuide;
    private Button btnHeroLaunchColab;
    private Button btnHeroPasteLink;
    private LinearLayout cardModelLoading;
    private TextView tvLoadStage, tvLoadPct;
    private ProgressBar pbModelLoad;

    private EditText etPrompt;
    private TextView btnSamplePrompt;
    private TextView btnClearPrompt;

    private LinearLayout btnPickFirstFrame;
    private ImageView ivFirstThumb;
    private TextView tvFirstLabel;
    private LinearLayout btnPickLastFrame;
    private ImageView ivLastThumb;
    private TextView tvLastLabel;

    private Button pillAspect169, pillAspect916, pillAspect11;
    private Button pillDurShort, pillDurMedium, pillDurLong, pillDur15s;
    private Button pillQualFast, pillQualHd;
    private Button pillStep4, pillStep8, pillStep25;
    private Button btnGenerate;

    private LinearLayout cardProgress;
    private TextView tvProgressStage, tvProgressPct, tvProgressSub;
    private ProgressBar progressBar;

    private LinearLayout cardPlayer;
    private TextView tvPlayerTitle, tvPlayerMeta, tvVideoLoading;
    private VideoView videoView;
    private Button btnSaveGallery, btnShareVideo;

    private LinearLayout historyContainer;
    private TextView tvHistoryEmpty, btnRefreshTasks;

    // State
    private String selectedAspect = "16:9";
    private String selectedDuration = "medium";
    private String selectedQuality = "fast";
    private int selectedSteps = 4;
    private long healthPollIntervalMs = 10000L;

    private String lastGpuName = "未连接";
    private String lastModelPrecision = "nf4_fast";
    private String lastRequestedPrecision = "auto";
    private String lastModelMode = "turbo_4step";

    private String firstFrameB64 = null;
    private String lastFrameB64 = null;

    private String pendingClipboardUrl = null;
    private String pendingClipboardPin = null;

    private String activeTaskId = null;
    private String currentPlayingTaskId = null;
    private File currentPlayingFile = null;
    private Uri savedGalleryUri = null;
    private boolean pendingSaveAfterPerm = false;

    private boolean isDestroyedFlag = false;

    private final Runnable healthLoop = new Runnable() {
        @Override
        public void run() {
            if (isDestroyedFlag) return;
            checkHealthOnce(false);
            mainHandler.postDelayed(this, healthPollIntervalMs);
        }
    };

    private final Runnable taskPollLoop = new Runnable() {
        @Override
        public void run() {
            if (isDestroyedFlag || activeTaskId == null) return;
            pollActiveTaskOnce();
            mainHandler.postDelayed(this, 2500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        if (prefs.getInt(KEY_SCHEMA_VER, 0) < PREFS_SCHEMA_VERSION) {
            prefs.edit()
                    .putInt(KEY_SCHEMA_VER, PREFS_SCHEMA_VERSION)
                    .putString(KEY_SERVER_URL, DEFAULT_SERVER_URL)
                    .putString(KEY_ACCESS_PIN, DEFAULT_PIN)
                    .putString(KEY_COLAB_URL, DEFAULT_COLAB_URL)
                    .apply();
        }
        activeTaskId = prefs.getString(KEY_ACTIVE_TASK, null);

        bindViews();
        setupListeners();
        updateOptionPillsUI();
        renderLocalOrServerHistory(null);

        handleIncomingIntent(getIntent());
        if (activeTaskId != null) {
            cardProgress.setVisibility(View.VISIBLE);
            setKeepScreenAwake(true);
            mainHandler.post(taskPollLoop);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        checkClipboardForConnectLink();
        mainHandler.removeCallbacks(healthLoop);
        mainHandler.post(healthLoop);
        if (activeTaskId != null) {
            mainHandler.removeCallbacks(taskPollLoop);
            mainHandler.post(taskPollLoop);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        mainHandler.removeCallbacks(healthLoop);
        mainHandler.removeCallbacks(taskPollLoop);
    }

    @Override
    protected void onDestroy() {
        isDestroyedFlag = true;
        mainHandler.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        super.onDestroy();
    }

    private void bindViews() {
        tvStatus = findViewById(R.id.tvStatus);
        btnGpuModel = findViewById(R.id.btnGpuModel);
        btnOpenColab = findViewById(R.id.btnOpenColab);
        btnSettings = findViewById(R.id.btnSettings);
        bannerClipboard = findViewById(R.id.bannerClipboard);
        tvClipboardMsg = findViewById(R.id.tvClipboardMsg);
        btnApplyClipboard = findViewById(R.id.btnApplyClipboard);
        cardQuickGuide = findViewById(R.id.cardQuickGuide);
        btnHeroLaunchColab = findViewById(R.id.btnHeroLaunchColab);
        btnHeroPasteLink = findViewById(R.id.btnHeroPasteLink);
        cardModelLoading = findViewById(R.id.cardModelLoading);
        tvLoadStage = findViewById(R.id.tvLoadStage);
        tvLoadPct = findViewById(R.id.tvLoadPct);
        pbModelLoad = findViewById(R.id.pbModelLoad);

        etPrompt = findViewById(R.id.etPrompt);
        btnSamplePrompt = findViewById(R.id.btnSamplePrompt);
        btnClearPrompt = findViewById(R.id.btnClearPrompt);

        btnPickFirstFrame = findViewById(R.id.btnPickFirstFrame);
        ivFirstThumb = findViewById(R.id.ivFirstThumb);
        tvFirstLabel = findViewById(R.id.tvFirstLabel);
        btnPickLastFrame = findViewById(R.id.btnPickLastFrame);
        ivLastThumb = findViewById(R.id.ivLastThumb);
        tvLastLabel = findViewById(R.id.tvLastLabel);

        pillAspect169 = findViewById(R.id.pillAspect169);
        pillAspect916 = findViewById(R.id.pillAspect916);
        pillAspect11 = findViewById(R.id.pillAspect11);
        pillDurShort = findViewById(R.id.pillDurShort);
        pillDurMedium = findViewById(R.id.pillDurMedium);
        pillDurLong = findViewById(R.id.pillDurLong);
        pillDur15s = findViewById(R.id.pillDur15s);
        pillQualFast = findViewById(R.id.pillQualFast);
        pillQualHd = findViewById(R.id.pillQualHd);
        pillStep4 = findViewById(R.id.pillStep4);
        pillStep8 = findViewById(R.id.pillStep8);
        pillStep25 = findViewById(R.id.pillStep25);
        btnGenerate = findViewById(R.id.btnGenerate);

        cardProgress = findViewById(R.id.cardProgress);
        tvProgressStage = findViewById(R.id.tvProgressStage);
        tvProgressPct = findViewById(R.id.tvProgressPct);
        tvProgressSub = findViewById(R.id.tvProgressSub);
        progressBar = findViewById(R.id.progressBar);

        cardPlayer = findViewById(R.id.cardPlayer);
        tvPlayerTitle = findViewById(R.id.tvPlayerTitle);
        tvPlayerMeta = findViewById(R.id.tvPlayerMeta);
        tvVideoLoading = findViewById(R.id.tvVideoLoading);
        videoView = findViewById(R.id.videoView);
        btnSaveGallery = findViewById(R.id.btnSaveGallery);
        btnShareVideo = findViewById(R.id.btnShareVideo);

        historyContainer = findViewById(R.id.historyContainer);
        tvHistoryEmpty = findViewById(R.id.tvHistoryEmpty);
        btnRefreshTasks = findViewById(R.id.btnRefreshTasks);

        MediaController mc = new MediaController(this);
        mc.setAnchorView(videoView);
        videoView.setMediaController(mc);
        videoView.setOnPreparedListener(mp -> {
            mp.setLooping(true);
            videoView.start();
        });
        videoView.setOnErrorListener((mp, what, extra) -> {
            toast("视频播放出错 (" + what + ")");
            return true;
        });
    }

    private void setupListeners() {
        tvStatus.setOnClickListener(v -> {
            toast("正在刷新连接状态...");
            checkHealthOnce(true);
        });
        btnGpuModel.setOnClickListener(v -> showGpuModelDialog());
        btnOpenColab.setOnClickListener(v -> openColabInBrowser());
        btnHeroLaunchColab.setOnClickListener(v -> openColabInBrowser());
        btnHeroPasteLink.setOnClickListener(v -> pasteOrOpenConnectDialog());

        btnSettings.setOnClickListener(v -> showSettingsDialog());

        btnApplyClipboard.setOnClickListener(v -> {
            if (pendingClipboardUrl != null) {
                saveConnectionConfig(pendingClipboardUrl, pendingClipboardPin);
                bannerClipboard.setVisibility(View.GONE);
                pendingClipboardUrl = null;
                toast("已更新 Colab 服务地址，正在连接...");
                checkHealthOnce(true);
            }
        });

        btnSamplePrompt.setOnClickListener(v -> etPrompt.setText(
                "电影级写实镜头，一只橘猫戴着小墨镜在阳光洒满的咖啡馆窗边打哈欠，微风吹动窗帘，背景有轻柔爵士乐和咖啡机声，画面温暖细腻。"
        ));

        btnClearPrompt.setOnClickListener(v -> etPrompt.setText(""));

        btnPickFirstFrame.setOnClickListener(v -> {
            if (firstFrameB64 != null) {
                firstFrameB64 = null;
                ivFirstThumb.setVisibility(View.GONE);
                tvFirstLabel.setText("+ 首帧图 (可选)");
            } else {
                pickImage(REQ_PICK_FIRST);
            }
        });

        btnPickLastFrame.setOnClickListener(v -> {
            if (lastFrameB64 != null) {
                lastFrameB64 = null;
                ivLastThumb.setVisibility(View.GONE);
                tvLastLabel.setText("+ 尾帧图 (可选)");
            } else {
                pickImage(REQ_PICK_LAST);
            }
        });

        pillAspect169.setOnClickListener(v -> { selectedAspect = "16:9"; updateOptionPillsUI(); });
        pillAspect916.setOnClickListener(v -> { selectedAspect = "9:16"; updateOptionPillsUI(); });
        pillAspect11.setOnClickListener(v -> { selectedAspect = "1:1"; updateOptionPillsUI(); });

        pillDurShort.setOnClickListener(v -> { selectedDuration = "short"; updateOptionPillsUI(); });
        pillDurMedium.setOnClickListener(v -> { selectedDuration = "medium"; updateOptionPillsUI(); });
        pillDurLong.setOnClickListener(v -> { selectedDuration = "long"; updateOptionPillsUI(); });
        pillDur15s.setOnClickListener(v -> { selectedDuration = "max15s"; updateOptionPillsUI(); });

        pillQualFast.setOnClickListener(v -> { selectedQuality = "fast"; updateOptionPillsUI(); });
        pillQualHd.setOnClickListener(v -> { selectedQuality = "hd"; updateOptionPillsUI(); });

        pillStep4.setOnClickListener(v -> {
            selectedSteps = 4;
            updateOptionPillsUI();
            if (!"turbo_4step".equals(lastModelMode) && !getServerUrl().isEmpty()) {
                switchServerModel(lastRequestedPrecision, "turbo_4step");
            }
        });
        pillStep8.setOnClickListener(v -> {
            selectedSteps = 4;
            updateOptionPillsUI();
        });
        pillStep25.setOnClickListener(v -> {
            selectedSteps = 20;
            updateOptionPillsUI();
            if (!"standard_50step".equals(lastModelMode) && !getServerUrl().isEmpty()) {
                switchServerModel(lastRequestedPrecision, "standard_50step");
            }
        });

        btnGenerate.setOnClickListener(v -> submitGenerationTask());

        btnSaveGallery.setOnClickListener(v -> saveCurrentVideoToGallery());
        btnShareVideo.setOnClickListener(v -> shareCurrentVideo());
        btnRefreshTasks.setOnClickListener(v -> fetchRemoteTasks());
    }

    private void openColabInBrowser() {
        String colabUrl = prefs.getString(KEY_COLAB_URL, DEFAULT_COLAB_URL);
        if (colabUrl == null || colabUrl.trim().isEmpty()) {
            colabUrl = DEFAULT_COLAB_URL;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(colabUrl)));
        } catch (Exception e) {
            toast("无法打开浏览器: " + e.getMessage());
        }
    }

    private void pasteOrOpenConnectDialog() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData clip = cm.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence cs = clip.getItemAt(0).coerceToText(this);
                    if (cs != null) {
                        String text = cs.toString().trim();
                        if (applyConnectStringIfValid(text)) {
                            bannerClipboard.setVisibility(View.GONE);
                            toast("已识别连接口令，正在连接...");
                            checkHealthOnce(true);
                            return;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        showSettingsDialog();
    }

    private boolean applyConnectStringIfValid(String text) {
        if (text == null || text.isEmpty()) return false;
        String foundUrl = null;
        String foundPin = null;
        if (text.startsWith("minimaxh3://connect")) {
            Uri uri = Uri.parse(text);
            foundUrl = uri.getQueryParameter("url");
            foundPin = uri.getQueryParameter("token");
        } else if (text.startsWith("https://") && text.contains("trycloudflare.com")) {
            int idx = text.indexOf("/connect");
            foundUrl = idx > 0 ? text.substring(0, idx) : text;
            Uri uri = Uri.parse(text);
            foundPin = uri.getQueryParameter("token");
        }
        if (foundUrl != null && !foundUrl.trim().isEmpty()) {
            saveConnectionConfig(foundUrl, foundPin);
            return true;
        }
        return false;
    }

    private void updateOptionPillsUI() {
        stylePill(pillAspect169, "16:9".equals(selectedAspect));
        stylePill(pillAspect916, "9:16".equals(selectedAspect));
        stylePill(pillAspect11, "1:1".equals(selectedAspect));

        stylePill(pillDurShort, "short".equals(selectedDuration));
        stylePill(pillDurMedium, "medium".equals(selectedDuration));
        stylePill(pillDurLong, "long".equals(selectedDuration));
        stylePill(pillDur15s, "max15s".equals(selectedDuration));

        stylePill(pillQualFast, "fast".equals(selectedQuality));
        stylePill(pillQualHd, "hd".equals(selectedQuality));

        stylePill(pillStep4, selectedSteps <= 8);
        stylePill(pillStep8, false);
        stylePill(pillStep25, selectedSteps >= 20);
    }

    private void stylePill(Button btn, boolean selected) {
        btn.setBackgroundResource(selected ? R.drawable.bg_pill_selected : R.drawable.bg_btn_secondary);
        btn.setTextColor(selected ? 0xFFFFFFFF : 0xFFC9D1D9);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        Uri data = intent.getData();
        if (data != null && "minimaxh3".equalsIgnoreCase(data.getScheme())) {
            String url = data.getQueryParameter("url");
            String token = data.getQueryParameter("token");
            if (url != null && !url.trim().isEmpty()) {
                saveConnectionConfig(url, token);
                toast("已自动连接 Colab 服务！");
                checkHealthOnce(true);
            }
        }
    }

    private void checkClipboardForConnectLink() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return;
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            CharSequence cs = clip.getItemAt(0).coerceToText(this);
            if (cs == null) return;
            String text = cs.toString().trim();

            String foundUrl = null;
            String foundPin = null;

            if (text.startsWith("minimaxh3://connect")) {
                Uri uri = Uri.parse(text);
                foundUrl = uri.getQueryParameter("url");
                foundPin = uri.getQueryParameter("token");
            } else if (text.startsWith("https://") && text.contains("trycloudflare.com")) {
                int idx = text.indexOf("/connect");
                foundUrl = idx > 0 ? text.substring(0, idx) : text;
                Uri uri = Uri.parse(text);
                foundPin = uri.getQueryParameter("token");
            }

            if (foundUrl != null && !foundUrl.trim().isEmpty()) {
                String cleanNew = foundUrl.trim().replaceAll("/+$", "");
                String current = getServerUrl();
                if (!cleanNew.equals(current)) {
                    pendingClipboardUrl = cleanNew;
                    pendingClipboardPin = foundPin;
                    tvClipboardMsg.setText("检测到新服务地址:\n" + cleanNew);
                    bannerClipboard.setVisibility(View.VISIBLE);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void saveConnectionConfig(String url, String pin) {
        SharedPreferences.Editor ed = prefs.edit();
        if (url != null) {
            ed.putString(KEY_SERVER_URL, url.trim().replaceAll("/+$", ""));
        }
        if (pin != null && !pin.trim().isEmpty()) {
            ed.putString(KEY_ACCESS_PIN, pin.trim());
        }
        ed.apply();
    }

    private String getServerUrl() {
        return prefs.getString(KEY_SERVER_URL, "").trim();
    }

    private String getAccessPin() {
        String p = prefs.getString(KEY_ACCESS_PIN, DEFAULT_PIN).trim();
        return p.isEmpty() ? DEFAULT_PIN : p;
    }

    private void setKeepScreenAwake(boolean awake) {
        if (awake) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void showGpuModelDialog() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad / 2);
        scroll.addView(box);

        TextView tvCurr = new TextView(this);
        String precName = "int8_hq".equals(lastModelPrecision) ? "🔥 INT8 高画质" : "⚡ NF4 轻量版";
        tvCurr.setText("当前云端显卡：" + lastGpuName + "\n当前模型：" + precName + " · " + lastModelMode);
        tvCurr.setTextColor(0xFF7EE787);
        tvCurr.setTextSize(13);
        box.addView(tvCurr);

        TextView tvGpuListTitle = new TextView(this);
        tvGpuListTitle.setText("\nColab 显卡清单（笔记本默认 H100/A100 优先，切卡需在 Colab 点「代码执行程序 → 更改运行时类型」）：");
        tvGpuListTitle.setTextColor(0xFF93C5FD);
        tvGpuListTitle.setTextSize(13);
        box.addView(tvGpuListTitle);

        TextView tvGpuList = new TextView(this);
        tvGpuList.setText(
                "• H100 (80GB) ⭐ 默认首推：INT8高画质+15秒极速\n"
                + "• A100 (40/80GB) ⭐ 默认备选：INT8高画质主力卡\n"
                + "• G4 (RTX PRO 6000 · 96GB)：顶配显存，15秒高清无压力\n"
                + "• L4 (24GB)：缺卡自动兜底，已开磁盘卸载防爆内存\n"
                + "• T4 (16GB)：入门备用，仅推荐NF4短片\n"
                + "⚠️ 注意：请勿同时在电脑和手机两个标签页编辑同一个 Colab 笔记本，否则 Drive 会弹窗提示「自动保存失败」。"
        );
        tvGpuList.setTextColor(0xFFC9D1D9);
        tvGpuList.setTextSize(12);
        tvGpuList.setPadding(0, 8, 0, 12);
        box.addView(tvGpuList);

        TextView tvPrecLabel = new TextView(this);
        tvPrecLabel.setText("选择云端模型画质（可直接在 App 内热切换）：");
        tvPrecLabel.setTextColor(0xFF93C5FD);
        tvPrecLabel.setTextSize(13);
        box.addView(tvPrecLabel);

        final RadioGroup rgPrec = new RadioGroup(this);
        final RadioButton rbAuto = new RadioButton(this);
        rbAuto.setText("🤖 自动匹配（大显存用 INT8，L4/T4 用 NF4）");
        rbAuto.setTextColor(0xFFF0F6FC);
        final RadioButton rbInt8 = new RadioButton(this);
        rbInt8.setText("🔥 INT8 高画质版 (~62GB · 细节与人声更好)");
        rbInt8.setTextColor(0xFFF0F6FC);
        final RadioButton rbNf4 = new RadioButton(this);
        rbNf4.setText("⚡ NF4 轻量版 (~32GB · 省显存启动更快)");
        rbNf4.setTextColor(0xFFF0F6FC);
        rgPrec.addView(rbAuto);
        rgPrec.addView(rbInt8);
        rgPrec.addView(rbNf4);
        if ("int8_hq".equals(lastRequestedPrecision)) {
            rbInt8.setChecked(true);
        } else if ("nf4_fast".equals(lastRequestedPrecision)) {
            rbNf4.setChecked(true);
        } else {
            rbAuto.setChecked(true);
        }
        box.addView(rgPrec);

        TextView tvModeLabel = new TextView(this);
        tvModeLabel.setText("\n选择云端加速模式：");
        tvModeLabel.setTextColor(0xFF93C5FD);
        tvModeLabel.setTextSize(13);
        box.addView(tvModeLabel);

        final RadioGroup rgMode = new RadioGroup(this);
        final RadioButton rb4 = new RadioButton(this);
        rb4.setText("⚡ 4步 Turbo 极速（清晰推荐 · 已实测无雪花）");
        rb4.setTextColor(0xFFF0F6FC);
        final RadioButton rb50 = new RadioButton(this);
        rb50.setText("🎬 原版无蒸馏精绘（20步 · 最高细节）");
        rb50.setTextColor(0xFFF0F6FC);
        rgMode.addView(rb4);
        rgMode.addView(rb50);
        if ("standard_50step".equals(lastModelMode)) {
            rb50.setChecked(true);
        } else {
            rb4.setChecked(true);
        }
        box.addView(rgMode);

        new AlertDialog.Builder(this)
                .setTitle("云端显卡与模型切换")
                .setView(scroll)
                .setPositiveButton("立即热切换模型", (d, w) -> {
                    String nextPrec = rbInt8.isChecked() ? "int8_hq" : (rbNf4.isChecked() ? "nf4_fast" : "auto");
                    String nextMode = rb50.isChecked() ? "standard_50step" : "turbo_4step";
                    switchServerModel(nextPrec, nextMode);
                })
                .setNeutralButton("去 Colab 换 H100/A100", (d, w) -> openColabInBrowser())
                .setNegativeButton("关闭", null)
                .show();
    }

    private void switchServerModel(String precision, String mode) {
        final String url = getServerUrl();
        final String pin = getAccessPin();
        if (url.isEmpty()) {
            toast("请先连接 Colab 服务");
            return;
        }
        toast("正在通知云端切换模型，请看顶部进度条...");
        executor.execute(() -> {
            try {
                JSONObject payload = new JSONObject();
                payload.put("precision", precision);
                payload.put("mode", mode);
                ApiClient.postJson(url, "/api/switch-model", pin, payload, 15000);
                mainHandler.post(() -> {
                    if ("standard_50step".equals(mode)) selectedSteps = 20;
                    else selectedSteps = 4;
                    lastModelMode = mode;
                    updateOptionPillsUI();
                    checkHealthOnce(false);
                });
            } catch (Exception e) {
                mainHandler.post(() -> toast("切换失败: " + e.getMessage()));
            }
        });
    }

    private void showSettingsDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, 0);

        TextView t1 = new TextView(this);
        t1.setText("Colab 服务地址 (或粘贴完整连接口令)");
        t1.setTextColor(0xFF9CA3AF);
        t1.setTextSize(12);
        box.addView(t1);

        final EditText etUrl = new EditText(this);
        etUrl.setHint("https://xxxx.trycloudflare.com 或 minimaxh3://...");
        etUrl.setText(getServerUrl());
        etUrl.setTextColor(0xFFF0F6FC);
        box.addView(etUrl);

        TextView t2 = new TextView(this);
        t2.setText("访问密码 (与 Colab 第 1 格保持一致，默认 h3-8888)");
        t2.setTextColor(0xFF9CA3AF);
        t2.setTextSize(12);
        t2.setPadding(0, pad / 2, 0, 0);
        box.addView(t2);

        final EditText etPin = new EditText(this);
        etPin.setInputType(InputType.TYPE_CLASS_TEXT);
        etPin.setText(getAccessPin());
        etPin.setTextColor(0xFFF0F6FC);
        box.addView(etPin);

        TextView t3 = new TextView(this);
        t3.setText("你的 Colab 笔记本链接 (点「开Colab」直接打开)");
        t3.setTextColor(0xFF9CA3AF);
        t3.setTextSize(12);
        t3.setPadding(0, pad / 2, 0, 0);
        box.addView(t3);

        final EditText etColab = new EditText(this);
        etColab.setHint("https://colab.research.google.com/drive/...");
        etColab.setText(prefs.getString(KEY_COLAB_URL, DEFAULT_COLAB_URL));
        etColab.setTextColor(0xFFF0F6FC);
        box.addView(etColab);

        new AlertDialog.Builder(this)
                .setTitle("连接设置")
                .setView(box)
                .setPositiveButton("保存并测试", (dialog, which) -> {
                    String rawUrl = etUrl.getText().toString().trim();
                    String rawPin = etPin.getText().toString().trim();
                    String rawColab = etColab.getText().toString().trim();

                    if (rawUrl.startsWith("minimaxh3://connect")) {
                        Uri u = Uri.parse(rawUrl);
                        String parsedUrl = u.getQueryParameter("url");
                        String parsedPin = u.getQueryParameter("token");
                        if (parsedUrl != null) rawUrl = parsedUrl;
                        if (parsedPin != null && !parsedPin.isEmpty()) rawPin = parsedPin;
                    }
                    saveConnectionConfig(rawUrl, rawPin);
                    if (!rawColab.isEmpty()) {
                        prefs.edit().putString(KEY_COLAB_URL, rawColab).apply();
                    }
                    checkHealthOnce(true);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void checkHealthOnce(boolean showToast) {
        final String url = getServerUrl();
        final String pin = getAccessPin();
        if (url.isEmpty()) {
            tvStatus.setText("🔴 未配置地址 · 请点下方一键启动");
            tvStatus.setTextColor(0xFFF87171);
            cardQuickGuide.setVisibility(View.VISIBLE);
            cardModelLoading.setVisibility(View.GONE);
            healthPollIntervalMs = 10000L;
            return;
        }
        executor.execute(() -> {
            long t0 = System.currentTimeMillis();
            try {
                JSONObject res = ApiClient.getJson(url, "/health", pin, 15000);
                long pingMs = System.currentTimeMillis() - t0;
                boolean authOk = res.optBoolean("auth_ok", false);
                String modelStatus = res.optString("model_status", "loading");
                int loadProgress = res.optInt("load_progress", 0);
                String modelMsg = res.optString("model_message", "");
                String gpu = res.optString("gpu_name", "");
                String prec = res.optString("model_precision", "nf4_fast");
                String reqPrec = res.optString("requested_precision", "auto");
                String mode = res.optString("model_mode", "turbo_4step");
                mainHandler.post(() -> {
                    lastGpuName = gpu.isEmpty() ? "未知显卡" : gpu;
                    lastModelPrecision = prec;
                    lastRequestedPrecision = reqPrec;
                    lastModelMode = mode;
                    selectedSteps = "standard_50step".equals(mode) ? 20 : 4;
                    updateOptionPillsUI();
                    cardQuickGuide.setVisibility(View.GONE);
                    if (!authOk) {
                        cardModelLoading.setVisibility(View.GONE);
                        healthPollIntervalMs = 10000L;
                        tvStatus.setText("🟡 已连上但密码不对 · 点右上角设置核对 PIN");
                        tvStatus.setTextColor(0xFFFBBF24);
                    } else if ("ready".equals(modelStatus)) {
                        cardModelLoading.setVisibility(View.GONE);
                        healthPollIntervalMs = 10000L;
                        String precTag = "int8_hq".equals(prec) ? "INT8高画质" : "NF4轻量";
                        tvStatus.setText("🟢 " + lastGpuName + " · " + precTag + " · " + pingMs + "ms");
                        tvStatus.setTextColor(0xFF4ADE80);
                        fetchRemoteTasks();
                    } else if ("error".equals(modelStatus)) {
                        cardModelLoading.setVisibility(View.GONE);
                        healthPollIntervalMs = 10000L;
                        tvStatus.setText("🔴 模型报错 · " + modelMsg);
                        tvStatus.setTextColor(0xFFF87171);
                    } else {
                        healthPollIntervalMs = 3000L;
                        cardModelLoading.setVisibility(View.VISIBLE);
                        pbModelLoad.setProgress(loadProgress);
                        tvLoadPct.setText(loadProgress + "%");
                        tvLoadStage.setText("⏳ " + (modelMsg.isEmpty() ? "正在准备模型..." : modelMsg));
                        tvStatus.setText("🟡 " + lastGpuName + " · 加载 " + loadProgress + "% (" + pingMs + "ms)");
                        tvStatus.setTextColor(0xFFFBBF24);
                    }
                    if (showToast) {
                        toast(tvStatus.getText().toString());
                    }
                });
            } catch (Exception e) {
                String reason = classifyConnError(e);
                mainHandler.post(() -> {
                    cardModelLoading.setVisibility(View.GONE);
                    healthPollIntervalMs = 8000L;
                    tvStatus.setText(reason);
                    tvStatus.setTextColor(0xFFF87171);
                    cardQuickGuide.setVisibility(View.VISIBLE);
                    if (showToast) {
                        toast(reason);
                    }
                });
            }
        });
    }

    private String classifyConnError(Exception e) {
        if (e instanceof ApiClient.HttpStatusException) {
            int code = ((ApiClient.HttpStatusException) e).code;
            if (code == 404 || code == 502 || code == 530) {
                return "🔴 Colab 通道已休眠/过期 · 请点下方重新启动 (HTTP " + code + ")";
            }
            return "🔴 服务端响应异常 (HTTP " + code + ") · 点此重试";
        }
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.US);
        if (msg.contains("timed out") || msg.contains("timeout")) {
            return "🔴 连接超时 · 请检查手机网络或代理，点此重试";
        }
        if (msg.contains("unable to resolve host") || msg.contains("unknownhost")) {
            return "🔴 域名无法解析 · 若刚启动请等 5 秒或点此重试";
        }
        return "🔴 未连上 Colab · 点此重试或重新启动服务";
    }

    private void pickImage(int reqCode) {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("image/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(Intent.createChooser(intent, "选择参考图片"), reqCode);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        final boolean isFirst = (requestCode == REQ_PICK_FIRST);
        if (!isFirst && requestCode != REQ_PICK_LAST) return;

        executor.execute(() -> {
            try {
                Bitmap bmp = decodeAndScaleBitmap(uri, 1280);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                bmp.compress(Bitmap.CompressFormat.JPEG, 88, baos);
                String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                mainHandler.post(() -> {
                    if (isFirst) {
                        firstFrameB64 = b64;
                        ivFirstThumb.setImageBitmap(bmp);
                        ivFirstThumb.setVisibility(View.VISIBLE);
                        tvFirstLabel.setText("首帧已选 (点此清除)");
                    } else {
                        lastFrameB64 = b64;
                        ivLastThumb.setImageBitmap(bmp);
                        ivLastThumb.setVisibility(View.VISIBLE);
                        tvLastLabel.setText("尾帧已选 (点此清除)");
                    }
                });
            } catch (Exception e) {
                mainHandler.post(() -> toast("读取图片失败: " + e.getMessage()));
            }
        });
    }

    private Bitmap decodeAndScaleBitmap(Uri uri, int maxDim) throws Exception {
        Bitmap raw;
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            raw = BitmapFactory.decodeStream(is);
        }
        if (raw == null) throw new Exception("无法解码图片");
        int w = raw.getWidth();
        int h = raw.getHeight();
        int maxSide = Math.max(w, h);
        if (maxSide <= maxDim) return raw;
        float scale = (float) maxDim / (float) maxSide;
        return Bitmap.createScaledBitmap(raw, Math.round(w * scale), Math.round(h * scale), true);
    }

    private void submitGenerationTask() {
        String prompt = etPrompt.getText().toString().trim();
        if (prompt.isEmpty()) {
            toast("请先输入想要生成的画面描述");
            return;
        }
        String url = getServerUrl();
        if (url.isEmpty()) {
            toast("请先启动 Colab 服务并一键连回 App");
            return;
        }
        String pin = getAccessPin();

        btnGenerate.setEnabled(false);
        btnGenerate.setText("正在提交任务...");

        executor.execute(() -> {
            try {
                JSONObject payload = new JSONObject();
                payload.put("prompt", prompt);
                payload.put("aspect", selectedAspect);
                payload.put("quality", selectedQuality);
                payload.put("duration", selectedDuration);
                payload.put("steps", selectedSteps);
                if (firstFrameB64 != null) payload.put("first_frame_b64", firstFrameB64);
                if (lastFrameB64 != null) payload.put("last_frame_b64", lastFrameB64);

                JSONObject res = ApiClient.postJson(url, "/api/generate", pin, payload, 25000);
                String tid = res.getString("task_id");
                mainHandler.post(() -> {
                    btnGenerate.setEnabled(true);
                    btnGenerate.setText("✨ 开始生成视频");
                    activeTaskId = tid;
                    prefs.edit().putString(KEY_ACTIVE_TASK, tid).apply();
                    setKeepScreenAwake(true);
                    cardProgress.setVisibility(View.VISIBLE);
                    progressBar.setProgress(3);
                    tvProgressPct.setText("3%");
                    tvProgressStage.setText("已提交，正在排队...");
                    mainHandler.removeCallbacks(taskPollLoop);
                    mainHandler.post(taskPollLoop);
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    btnGenerate.setEnabled(true);
                    btnGenerate.setText("✨ 开始生成视频");
                    toast("提交失败: " + e.getMessage());
                });
            }
        });
    }

    private void pollActiveTaskOnce() {
        final String tid = activeTaskId;
        final String url = getServerUrl();
        final String pin = getAccessPin();
        if (tid == null || url.isEmpty()) return;

        executor.execute(() -> {
            try {
                JSONObject task = ApiClient.getJson(url, "/api/tasks/" + tid, pin, 15000);
                String status = task.optString("status", "queued");
                int pct = task.optInt("progress", 0);
                String stage = task.optString("stage", "处理中...");
                mainHandler.post(() -> {
                    cardProgress.setVisibility(View.VISIBLE);
                    progressBar.setProgress(pct);
                    tvProgressPct.setText(pct + "%");
                    tvProgressStage.setText(stage);

                    if ("done".equals(status)) {
                        activeTaskId = null;
                        prefs.edit().remove(KEY_ACTIVE_TASK).apply();
                        mainHandler.removeCallbacks(taskPollLoop);
                        setKeepScreenAwake(false);
                        cardProgress.setVisibility(View.GONE);
                        toast("🎉 视频生成完成！");
                        saveTaskToLocalHistory(task);
                        openTaskInPlayer(task);
                        fetchRemoteTasks();
                    } else if ("failed".equals(status)) {
                        activeTaskId = null;
                        prefs.edit().remove(KEY_ACTIVE_TASK).apply();
                        mainHandler.removeCallbacks(taskPollLoop);
                        setKeepScreenAwake(false);
                        cardProgress.setVisibility(View.GONE);
                        toast("生成失败: " + task.optString("error", "未知错误"));
                    }
                });
            } catch (Exception e) {
                mainHandler.post(() -> tvProgressSub.setText("等待服务响应... (" + e.getMessage() + ")"));
            }
        });
    }

    private File getCachedVideoFile(String taskId) {
        File dir = new File(getCacheDir(), "videos");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return new File(dir, taskId + ".mp4");
    }

    private void openTaskInPlayer(JSONObject task) {
        String tid = task.optString("task_id");
        if (tid.isEmpty()) return;
        currentPlayingTaskId = tid;
        savedGalleryUri = null;
        btnSaveGallery.setText("📥 保存到手机相册");
        cardPlayer.setVisibility(View.VISIBLE);

        String prompt = task.optString("prompt", "MiniMax-H3 视频");
        double sec = task.optDouble("duration_sec", 0);
        int w = task.optInt("width", 0);
        int h = task.optInt("height", 0);
        tvPlayerTitle.setText(prompt);
        tvPlayerMeta.setText((w > 0 ? (w + "×" + h + " · ") : "") + (sec > 0 ? String.format(Locale.US, "%.1fs生成", sec) : ""));

        File localMp4 = getCachedVideoFile(tid);
        if (localMp4.exists() && localMp4.length() > 100) {
            playLocalFile(localMp4);
            return;
        }

        String url = getServerUrl();
        String pin = getAccessPin();
        if (url.isEmpty()) {
            toast("本地未缓存该视频且 Colab 未连接");
            return;
        }

        tvVideoLoading.setVisibility(View.VISIBLE);
        executor.execute(() -> {
            try {
                ApiClient.downloadFile(url, "/api/videos/" + tid + ".mp4", pin, localMp4);
                mainHandler.post(() -> {
                    tvVideoLoading.setVisibility(View.GONE);
                    if (tid.equals(currentPlayingTaskId)) {
                        playLocalFile(localMp4);
                    }
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    tvVideoLoading.setVisibility(View.GONE);
                    toast("视频拉取失败: " + e.getMessage());
                });
            }
        });
    }

    private void playLocalFile(File mp4) {
        currentPlayingFile = mp4;
        videoView.setVideoURI(Uri.fromFile(mp4));
        videoView.requestFocus();
    }

    private void saveCurrentVideoToGallery() {
        if (currentPlayingFile == null || !currentPlayingFile.exists()) {
            toast("视频还在下载中，请稍候");
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                pendingSaveAfterPerm = true;
                requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE_PERM);
                return;
            }
        }
        btnSaveGallery.setEnabled(false);
        btnSaveGallery.setText("正在写入相册...");
        final File src = currentPlayingFile;
        final String name = "MiniMaxH3_" + (currentPlayingTaskId != null ? currentPlayingTaskId : System.currentTimeMillis()) + ".mp4";
        executor.execute(() -> {
            try {
                Uri outUri = GallerySaver.saveVideoToGallery(this, src, name);
                mainHandler.post(() -> {
                    savedGalleryUri = outUri;
                    btnSaveGallery.setEnabled(true);
                    btnSaveGallery.setText("✅ 已存相册 (再存一份)");
                    toast("已保存到手机相册 (Movies/MiniMaxH3)");
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    btnSaveGallery.setEnabled(true);
                    btnSaveGallery.setText("📥 保存到手机相册");
                    toast("保存失败: " + e.getMessage());
                });
            }
        });
    }

    private void shareCurrentVideo() {
        if (currentPlayingFile == null || !currentPlayingFile.exists()) {
            toast("视频尚未下载完成");
            return;
        }
        executor.execute(() -> {
            try {
                Uri shareUri = savedGalleryUri;
                if (shareUri == null) {
                    String name = "MiniMaxH3_" + (currentPlayingTaskId != null ? currentPlayingTaskId : System.currentTimeMillis()) + ".mp4";
                    shareUri = GallerySaver.saveVideoToGallery(this, currentPlayingFile, name);
                    savedGalleryUri = shareUri;
                }
                final Uri finalUri = shareUri;
                mainHandler.post(() -> {
                    Intent share = new Intent(Intent.ACTION_SEND);
                    share.setType("video/mp4");
                    share.putExtra(Intent.EXTRA_STREAM, finalUri);
                    share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(share, "分享 MiniMax-H3 视频"));
                });
            } catch (Exception e) {
                mainHandler.post(() -> toast("分享准备失败: " + e.getMessage()));
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_WRITE_PERM && pendingSaveAfterPerm) {
            pendingSaveAfterPerm = false;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                saveCurrentVideoToGallery();
            } else {
                toast("需要存储权限才能保存到相册");
            }
        }
    }

    private void fetchRemoteTasks() {
        final String url = getServerUrl();
        final String pin = getAccessPin();
        if (url.isEmpty()) return;

        executor.execute(() -> {
            try {
                JSONObject res = ApiClient.getJson(url, "/api/tasks", pin, 15000);
                JSONArray arr = res.optJSONArray("tasks");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject item = arr.optJSONObject(i);
                        if (item != null && "done".equals(item.optString("status"))) {
                            saveTaskToLocalHistory(item);
                        }
                    }
                }
                mainHandler.post(() -> renderLocalOrServerHistory(arr));
            } catch (Exception ignored) {
            }
        });
    }

    private void saveTaskToLocalHistory(JSONObject task) {
        try {
            String tid = task.optString("task_id");
            if (tid.isEmpty()) return;
            JSONArray current = new JSONArray(prefs.getString(KEY_LOCAL_HISTORY, "[]"));
            JSONArray next = new JSONArray();
            next.put(task);
            for (int i = 0; i < current.length() && next.length() < 20; i++) {
                JSONObject old = current.optJSONObject(i);
                if (old != null && !tid.equals(old.optString("task_id"))) {
                    next.put(old);
                }
            }
            prefs.edit().putString(KEY_LOCAL_HISTORY, next.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    private void renderLocalOrServerHistory(JSONArray remoteArr) {
        try {
            JSONArray list = (remoteArr != null && remoteArr.length() > 0)
                    ? remoteArr
                    : new JSONArray(prefs.getString(KEY_LOCAL_HISTORY, "[]"));

            historyContainer.removeAllViews();
            int count = 0;
            SimpleDateFormat sdf = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
            int pad = (int) (12 * getResources().getDisplayMetrics().density);

            for (int i = 0; i < list.length(); i++) {
                final JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                String status = item.optString("status", "");
                if (!"done".equals(status) && !"running".equals(status) && !"queued".equals(status)) {
                    continue;
                }
                count++;
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setBackgroundResource(R.drawable.bg_card);
                row.setPadding(pad, pad, pad, pad);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                );
                lp.bottomMargin = (int) (8 * getResources().getDisplayMetrics().density);
                row.setLayoutParams(lp);

                TextView title = new TextView(this);
                title.setText(item.optString("prompt", "无标题"));
                title.setTextColor(0xFFF0F6FC);
                title.setTextSize(14);
                title.setMaxLines(2);
                row.addView(title);

                long ts = (long) (item.optDouble("created_at", 0) * 1000.0);
                String timeStr = ts > 0 ? sdf.format(new Date(ts)) : "";
                boolean cached = getCachedVideoFile(item.optString("task_id")).exists();
                String subTxt = ("done".equals(status) ? "✅ 已完成" : "⏳ " + item.optString("stage"))
                        + " · " + item.optString("aspect", "16:9")
                        + (cached ? " · 已缓存本地" : "")
                        + (timeStr.isEmpty() ? "" : " · " + timeStr);

                TextView sub = new TextView(this);
                sub.setText(subTxt);
                sub.setTextColor(0xFF8B949E);
                sub.setTextSize(12);
                sub.setPadding(0, 6, 0, 0);
                row.addView(sub);

                if ("done".equals(status)) {
                    row.setOnClickListener(v -> openTaskInPlayer(item));
                }
                historyContainer.addView(row);
            }
            tvHistoryEmpty.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
        } catch (Exception ignored) {
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
