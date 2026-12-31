package com.chudu.chargeplug;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQ_FILE = 42;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());

    // palette (light / dark)
    private boolean dark;
    private int colBg, colCard, colText, colSub, colAccent, colAccent2, colWarn, colLine;

    private BatteryRing ring;
    private TextView chargeStateView;
    private TextView chipPlug, chipArm, chipHome;
    private TextView homeView;
    private TextView configView;
    private TextView guideView;
    private Button qrLoginButton;
    private String loginRegion = "cn";
    private TextView logView;
    private EditText lowInput, highInput, pasteInput, ipInput, tokenInput;

    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            refreshUi();
            handler.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        dark = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        if (dark) {
            colBg = 0xFF0E151B; colCard = 0xFF18222B; colText = 0xFFF2F7FA;
            colSub = 0xFF9DB2C0; colAccent = 0xFF2BD9A9; colAccent2 = 0xFF1B9AAA;
            colWarn = 0xFFFFB703; colLine = 0xFF26333F;
        } else {
            colBg = 0xFFF2F5F7; colCard = 0xFFFFFFFF; colText = 0xFF12242E;
            colSub = 0xFF5B7180; colAccent = 0xFF0B8A6F; colAccent2 = 0xFF0B4F6C;
            colWarn = 0xFFD98E00; colLine = 0xFFE1E9EE;
        }
        buildUi();
        try {
            ChargeService.start(this, ChargeService.ACTION_MONITOR);
        } catch (Exception e) {
            Store.log(this, "启动监控服务失败：" + e.getMessage());
        }
        handler.post(refresher);
    }

    @Override protected void onDestroy() {
        handler.removeCallbacks(refresher);
        executor.shutdownNow();
        super.onDestroy();
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---------- UI building blocks ----------
    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private LinearLayout card(String title) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(colCard, 18));
        c.setPadding(dp(18), dp(14), dp(18), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(12), 0, 0);
        c.setLayoutParams(lp);
        if (title != null) {
            TextView t = new TextView(this);
            t.setText(title);
            t.setTextSize(15);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setTextColor(colText);
            t.setPadding(0, 0, 0, dp(8));
            c.addView(t);
        }
        return c;
    }

    private TextView text(String s, float size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    private Button primaryButton(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{colAccent, colAccent2});
        g.setCornerRadius(dp(14));
        b.setBackground(g);
        b.setPadding(0, dp(12), 0, dp(12));
        b.setOnClickListener(l);
        return b;
    }

    private Button softButton(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(14);
        b.setTextColor(colAccent);
        b.setAllCaps(false);
        GradientDrawable g = rounded(dark ? 0xFF1E2E3A : 0xFFE8F4F1, 12);
        b.setBackground(g);
        b.setPadding(dp(6), dp(10), dp(6), dp(10));
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout row(View... views) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        for (View v : views) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.setMargins(dp(3), dp(3), dp(3), dp(3));
            r.addView(v, lp);
        }
        return r;
    }

    private TextView chip(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(13);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(8), dp(7), dp(8), dp(7));
        t.setTextColor(colSub);
        t.setBackground(rounded(dark ? 0xFF1E2E3A : 0xFFEDF2F5, 999));
        return t;
    }

    private void setChip(TextView t, String s, boolean active, boolean warn) {
        t.setText(s);
        if (active) {
            t.setTextColor(Color.WHITE);
            t.setBackground(rounded(colAccent, 999));
        } else if (warn) {
            t.setTextColor(Color.WHITE);
            t.setBackground(rounded(colWarn, 999));
        } else {
            t.setTextColor(colSub);
            t.setBackground(rounded(dark ? 0xFF1E2E3A : 0xFFEDF2F5, 999));
        }
    }

    private EditText input(String hint, boolean number) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setTextSize(15);
        e.setTextColor(colText);
        e.setHintTextColor(colSub);
        e.setBackground(rounded(dark ? 0xFF101A22 : 0xFFF2F5F7, 12));
        e.setPadding(dp(14), dp(11), dp(14), dp(11));
        if (number) {
            e.setInputType(InputType.TYPE_CLASS_NUMBER);
            e.setGravity(Gravity.CENTER);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(4), 0, dp(4));
        e.setLayoutParams(lp);
        return e;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(colBg);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(20), dp(18), dp(32));
        scroll.addView(root);

        TextView title = text("手机充电插座", 26, colText);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);
        TextView sub = text("在家自动充电 · 在外不碰家里插座", 13, colSub);
        sub.setPadding(0, dp(2), 0, dp(4));
        root.addView(sub);

        // hero card: battery ring + chips + main actions
        LinearLayout hero = card(null);
        ring = new BatteryRing();
        LinearLayout.LayoutParams ringLp = new LinearLayout.LayoutParams(dp(190), dp(190));
        ringLp.gravity = Gravity.CENTER_HORIZONTAL;
        ring.setLayoutParams(ringLp);
        hero.addView(ring);
        chargeStateView = text("", 14, colSub);
        chargeStateView.setGravity(Gravity.CENTER);
        hero.addView(chargeStateView);
        chipPlug = chip("插座未知");
        chipArm = chip("未武装");
        chipHome = chip("在家未确认");
        hero.addView(row(chipPlug, chipArm, chipHome));
        Button start = primaryButton("开始充电", v -> {
            if (saveThresholds()) {
                ChargeService.start(this, ChargeService.ACTION_START_CHARGE);
                toast("正在确认在家状态…");
            }
        });
        LinearLayout.LayoutParams startLp = new LinearLayout.LayoutParams(-1, -2);
        startLp.setMargins(dp(3), dp(10), dp(3), dp(3));
        start.setLayoutParams(startLp);
        hero.addView(start);
        hero.addView(row(
                softButton("停止自动充电", v -> ChargeService.start(this, ChargeService.ACTION_STOP)),
                softButton("停止监控服务", v -> {
                    ChargeService.start(this, ChargeService.ACTION_STOP_SERVICE);
                    toast("监控服务已停止，自动开关电不会工作");
                })));
        root.addView(hero);

        // first-run guide (checklist reflects real state)
        LinearLayout guide = card("首次使用引导");
        guideView = text("", 14, colSub);
        guide.addView(guideView);
        root.addView(guide);

        // home card
        LinearLayout home = card("家里判定");
        homeView = text("", 14, colSub);
        home.addView(homeView);
        home.addView(row(
                softButton("设为家里", v -> learnHome()),
                softButton("重新判断", v -> {
                    ChargeService.start(this, ChargeService.ACTION_JUDGE_HOME);
                    toast("正在判断是否在家…");
                })));
        TextView homeHint = text("在家连上家里 WiFi 后点一次「设为家里」即可；"
                + "之后手机 WiFi 关着也能靠在家会话+扫描/定位判断。", 12, colSub);
        homeHint.setPadding(0, dp(6), 0, 0);
        home.addView(homeHint);
        root.addView(home);

        // thresholds
        SharedPreferences p = Store.prefs(this);
        LinearLayout thr = card("自动充电阈值");
        LinearLayout thrRow = new LinearLayout(this);
        thrRow.setOrientation(LinearLayout.HORIZONTAL);
        thrRow.setGravity(Gravity.CENTER_VERTICAL);
        lowInput = input("低阈值", true);
        lowInput.setText(String.valueOf(p.getInt("low", 20)));
        highInput = input("高阈值", true);
        highInput.setText(String.valueOf(p.getInt("high", 80)));
        TextView lowLabel = text("掉到 ", 14, colSub);
        TextView midLabel = text(" % 开电，充到 ", 14, colSub);
        TextView highLabel = text(" % 关电", 14, colSub);
        thrRow.addView(lowLabel);
        thrRow.addView(lowInput, new LinearLayout.LayoutParams(0, -2, 1));
        thrRow.addView(midLabel);
        thrRow.addView(highInput, new LinearLayout.LayoutParams(0, -2, 1));
        thrRow.addView(highLabel);
        thr.addView(thrRow);
        thr.addView(row(softButton("保存阈值", v -> saveThresholds())));
        root.addView(thr);

        // manual control
        LinearLayout manual = card("手动控制（首次测试先用这里验证通道）");
        manual.addView(row(
                softButton("手动开", v -> manual(true)),
                softButton("手动关", v -> manual(false)),
                softButton("刷新状态", v -> refreshPlug())));
        root.addView(manual);

        // config
        LinearLayout cfg = card("插座配置");
        configView = text("", 14, colSub);
        cfg.addView(configView);
        qrLoginButton = primaryButton("扫码登录米家（推荐）", v -> startQrLogin());
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(-1, -2);
        qrLp.setMargins(dp(3), dp(10), dp(3), dp(3));
        qrLoginButton.setLayoutParams(qrLp);
        cfg.addView(qrLoginButton);
        cfg.addView(row(softButton("米家地区：中国大陆（cn）", v -> pickRegion())));
        TextView qrHint = text("点上面按钮生成二维码，用米家 App 扫一扫确认，"
                + "再选手机充电用的插座即可。凭据只加密保存在本机，不上传。"
                + "下面的粘贴/文件导入是备用方式。", 12, colSub);
        qrHint.setPadding(0, dp(6), 0, 0);
        cfg.addView(qrHint);
        pasteInput = input("粘贴电脑工具生成的配置文本", false);
        pasteInput.setMinLines(2);
        cfg.addView(pasteInput);
        cfg.addView(row(
                softButton("粘贴导入", v -> importConfig(pasteInput.getText().toString())),
                softButton("从文件导入", v -> pickFile())));
        ipInput = input("或手动填插座 IP，如 192.168.1.50", false);
        tokenInput = input("Token（32 位十六进制，无云通道）", false);
        cfg.addView(ipInput);
        cfg.addView(tokenInput);
        cfg.addView(row(softButton("保存手动配置", v -> saveManual())));
        root.addView(cfg);

        // permissions
        LinearLayout perm = card("系统设置引导");
        perm.addView(row(
                softButton("通知权限", v -> requestNotif()),
                softButton("定位权限", v -> requestLocation())));
        perm.addView(row(
                softButton("后台定位", v -> requestBackgroundLocation()),
                softButton("电池白名单", v -> batteryWhitelist())));
        perm.addView(row(softButton("自启动设置", v -> autostartSettings())));
        root.addView(perm);

        // log
        LinearLayout log = card("日志（在家判断与开关决定都在这里）");
        logView = text("", 12, colSub);
        logView.setTypeface(Typeface.MONOSPACE);
        log.addView(logView);
        root.addView(log);

        setContentView(scroll);
    }

    /** Ring showing battery level with the percentage in the middle. */
    private final class BatteryRing extends View {
        private int level = -1;
        private boolean charging;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        BatteryRing() { super(MainActivity.this); }

        void set(int level, boolean charging) {
            this.level = level;
            this.charging = charging;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float size = Math.min(getWidth(), getHeight());
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float stroke = dp(13);
            float r = size / 2f - stroke;
            RectF oval = new RectF(cx - r, cy - r, cx + r, cy + r);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(colLine);
            canvas.drawArc(oval, 0, 360, false, paint);
            if (level >= 0) {
                int color = level <= Store.prefs(getContext()).getInt("low", 20)
                        ? colWarn : colAccent;
                paint.setColor(color);
                canvas.drawArc(oval, -90, level * 3.6f, false, paint);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            paint.setColor(colText);
            paint.setTextSize(dp(44));
            String pct = level < 0 ? "--%" : level + "%";
            canvas.drawText(pct, cx, cy + dp(6), paint);
            paint.setTypeface(Typeface.DEFAULT);
            paint.setTextSize(dp(13));
            paint.setColor(colSub);
            canvas.drawText(charging ? "充电中" : "未充电", cx, cy + dp(30), paint);
        }
    }

    // ---------- actions ----------
    private boolean saveThresholds() {
        try {
            int low = Integer.parseInt(lowInput.getText().toString().trim());
            int high = Integer.parseInt(highInput.getText().toString().trim());
            if (low < 5 || high > 100 || low >= high) {
                toast("阈值不合法：需 5 ≤ 低 < 高 ≤ 100");
                return false;
            }
            Store.prefs(this).edit().putInt("low", low).putInt("high", high).apply();
            Store.log(this, "阈值已保存：" + low + "%开 / " + high + "%关");
            toast("阈值已保存");
            return true;
        } catch (Exception e) {
            toast("阈值请输入数字");
            return false;
        }
    }

    private void learnHome() {
        toast("正在记录家里 WiFi 与位置…");
        executor.execute(() -> {
            String msg = HomeJudge.learnHome(this);
            toastUi(msg);
            handler.post(this::refreshUi);
        });
    }

    private void manual(boolean on) {
        executor.execute(() -> {
            try {
                PlugController.Result r = PlugController.setPower(this, on, true);
                Store.prefs(this).edit().putInt("plug_state", on ? 1 : 0).apply();
                Store.log(this, "手动" + (on ? "开" : "关") + "插座成功（" + r.channel + "）");
                toastUi("插座已" + (on ? "打开" : "关闭") + "（" + r.channel + "）");
            } catch (Exception e) {
                Store.log(this, "手动" + (on ? "开" : "关") + "插座失败：" + e.getMessage());
                toastUi("操作失败：" + e.getMessage());
            }
        });
    }

    private void refreshPlug() {
        executor.execute(() -> {
            try {
                PlugController.Result r = PlugController.getPower(this);
                Store.prefs(this).edit().putInt("plug_state", r.power ? 1 : 0).apply();
                Store.log(this, "刷新插座状态：" + (r.power ? "开" : "关")
                        + "（" + r.channel + "）");
                toastUi("插座当前：" + (r.power ? "开" : "关"));
            } catch (Exception e) {
                Store.log(this, "刷新插座状态失败：" + e.getMessage());
                toastUi("刷新失败：" + e.getMessage());
            }
        });
    }

    private void importConfig(String text) {
        try {
            String cleaned = text.replaceAll("\\s", "");
            if (cleaned.isEmpty()) { toast("请先粘贴配置文本"); return; }
            String json = new String(Base64.decode(cleaned, Base64.DEFAULT),
                    StandardCharsets.UTF_8);
            JSONObject cfg = new JSONObject(json);
            String err = Store.validateConfig(cfg);
            if (err != null) { toast("配置不合法：" + err); return; }
            Store.saveConfig(this, cfg);
            pasteInput.setText("");
            Store.log(this, "配置已导入：" + cfg.optString("name", "插座")
                    + "，云通道" + (new XiaomiCloud(cfg).available() ? "可用" : "无"));
            toast("配置导入成功，建议先手动开/关测试");
            refreshUi();
        } catch (Exception e) {
            toast("导入失败：配置文本不完整或已损坏");
        }
    }

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.setType("*/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(i, REQ_FILE);
    }

    @Override protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req != REQ_FILE || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        executor.execute(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri);
                 BufferedReader br = new BufferedReader(
                         new InputStreamReader(in, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                handler.post(() -> importConfig(sb.toString()));
            } catch (Exception e) {
                toastUi("读取配置文件失败");
            }
        });
    }

    private void saveManual() {
        try {
            JSONObject cfg = new JSONObject();
            cfg.put("name", "手动配置插座");
            cfg.put("model", "cuco.plug.v3");
            cfg.put("localip", ipInput.getText().toString().trim());
            cfg.put("token", tokenInput.getText().toString().trim().toLowerCase());
            cfg.put("region", "cn");
            String err = Store.validateConfig(cfg);
            if (err != null) { toast("配置不合法：" + err); return; }
            Store.saveConfig(this, cfg);
            tokenInput.setText("");
            Store.log(this, "手动局域网配置已保存（无云通道，手机WiFi关时无法控制）");
            toast("已保存，建议先手动开/关测试");
            refreshUi();
        } catch (Exception e) {
            toast("保存失败：" + e.getMessage());
        }
    }


    // ---------- in-app Xiaomi QR login ----------
    private void pickRegion() {
        String[] labels = {"中国大陆 (cn)", "台湾 (tw)", "新加坡 (sg)", "德国 (de)",
                "美国 (us)", "俄罗斯 (ru)", "印度 (in)"};
        String[] codes = {"cn", "tw", "sg", "de", "us", "ru", "in"};
        new AlertDialog.Builder(this)
                .setTitle("选择米家账号地区")
                .setItems(labels, (d, which) -> {
                    loginRegion = codes[which];
                    toast("已选地区：" + labels[which] + "，须与米家 App 里一致");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void startQrLogin() {
        QrLogin login = new QrLogin();
        ImageView qrImage = new ImageView(this);
        qrImage.setBackgroundColor(Color.WHITE);
        qrImage.setPadding(dp(16), dp(16), dp(16), dp(16));
        qrImage.setAdjustViewBounds(true);
        TextView status = text(LoginLogic.statusText(LoginLogic.State.FETCHING_QR),
                14, colSub);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(16), dp(10), dp(16), dp(4));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(qrImage, new LinearLayout.LayoutParams(-1, dp(320)));
        box.addView(status);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("扫码登录米家")
                .setView(box)
                .setNegativeButton("取消", (d, w) -> login.cancel())
                .setNeutralButton("刷新二维码", null)
                .create();
        dialog.setOnDismissListener(d -> login.cancel());
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            login.cancel();
            dialog.dismiss();
            startQrLogin();
        });
        Store.log(this, "开始扫码登录米家（地区 " + loginRegion + "）");
        new Thread(() -> {
            try {
                byte[] image = login.begin();
                Bitmap bmp = BitmapFactory.decodeByteArray(image, 0, image.length);
                handler.post(() -> {
                    if (bmp != null) qrImage.setImageBitmap(bmp);
                    status.setText(LoginLogic.statusText(LoginLogic.State.WAITING_SCAN));
                });
                while (true) {
                    LoginLogic.PollOutcome outcome = login.pollOnce();
                    if (outcome == LoginLogic.PollOutcome.CONFIRMED) break;
                    if (outcome == LoginLogic.PollOutcome.EXPIRED) {
                        handler.post(() -> status.setText(
                                LoginLogic.statusText(LoginLogic.State.EXPIRED)));
                        Store.log(this, "扫码登录二维码已过期");
                        return;
                    }
                    Thread.sleep(800);
                }
                handler.post(() -> status.setText(
                        LoginLogic.statusText(LoginLogic.State.FETCHING_DEVICES)));
                List<QrLogin.Device> devices = login.devices(loginRegion);
                handler.post(() -> {
                    dialog.dismiss();
                    chooseDevice(login, devices);
                });
            } catch (Exception e) {
                if (!login.isCancelled()) {
                    Store.log(this, "扫码登录失败：" + e.getMessage());
                    handler.post(() -> {
                        status.setText(e.getMessage());
                        toast("扫码登录失败：" + e.getMessage());
                    });
                }
                login.close();
            }
        }, "qr-login").start();
    }

    private void chooseDevice(QrLogin login, List<QrLogin.Device> devices) {
        if (devices.isEmpty()) {
            login.close();
            toast("账号下没有找到设备，请确认米家地区选对、插座已添加到米家");
            Store.log(this, "扫码登录成功但设备列表为空（地区 " + loginRegion + "）");
            return;
        }
        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            QrLogin.Device d = devices.get(i);
            String tail = d.did.length() > 4
                    ? d.did.substring(d.did.length() - 4) : d.did;
            labels[i] = (d.supported() ? "✓ " : "（不支持）")
                    + (d.name.isEmpty() ? "未命名设备" : d.name)
                    + "\n" + d.model + " · IP " + d.localip + " · did尾号 " + tail;
        }
        new AlertDialog.Builder(this)
                .setTitle("选择手机充电用的插座")
                .setItems(labels, (dialog, which) -> {
                    QrLogin.Device d = devices.get(which);
                    if (!d.supported()) {
                        toast("目前只支持米家智能插座3（cuco.plug.v3）");
                        chooseDevice(login, devices);
                        return;
                    }
                    saveQrConfig(login, d);
                })
                .setNegativeButton("取消", (d, w) -> login.close())
                .setOnCancelListener(d -> login.close())
                .show();
    }

    private void saveQrConfig(QrLogin login, QrLogin.Device d) {
        try {
            JSONObject cfg = login.configFor(d, loginRegion);
            String err = Store.validateConfig(cfg);
            if (err != null) {
                toast("该插座配置不完整：" + err
                        + "。请确认用插座所属账号扫码、插座在线后重试");
                Store.log(this, "扫码选插座配置不完整：" + err);
                login.close();
                return;
            }
            Store.saveConfig(this, cfg);
            Store.log(this, "扫码登录配置已保存：" + d.name + "，云通道可用");
            toast("配置已保存。下一步：点「设为家里」，再手动开/关测试一次");
            refreshUi();
        } catch (Exception e) {
            toast("保存配置失败：" + e.getMessage());
        } finally {
            login.close();
        }
    }

    private void requestNotif() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        } else {
            toast("通知权限已开启");
        }
    }

    private void requestLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, 2);
            toast("定位只用于判断是否在家，防在外面误开插座");
        } else {
            toast("定位权限已开启，当前WiFi：" + String.valueOf(NetUtil.currentSsid(this)));
        }
    }

    private void requestBackgroundLocation() {
        if (Build.VERSION.SDK_INT < 29) {
            toast("此系统不需要单独的后台定位权限");
            return;
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                == PackageManager.PERMISSION_GRANTED) {
            toast("后台定位已开启");
            return;
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            requestLocation();
            toast("先开定位权限，再开后台定位（选始终允许）");
            return;
        }
        // Android 11+ sends the user to settings to pick "始终允许".
        requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, 3);
        toast("请选择「始终允许」，后台才能判断是否在家");
    }

    private void batteryWhitelist() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
            toast("已在电池优化白名单");
            return;
        }
        Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + getPackageName()));
        startActivity(i);
    }

    private void autostartSettings() {
        toast("在应用信息里打开：自启动、后台耗电管理设为允许后台运行");
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()));
        startActivity(i);
    }

    private void refreshUi() {
        Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int level = -1;
        boolean charging = false;
        if (i != null) {
            int l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int s = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (l >= 0 && s > 0) level = l * 100 / s;
            int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            int plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            charging = plugged != 0 && (status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL);
        }
        SharedPreferences p = Store.prefs(this);
        int plug = p.getInt("plug_state", -1);
        boolean armed = p.getBoolean("armed", false);
        ring.set(level, charging);
        int low = p.getInt("low", 20), high = p.getInt("high", 80);
        chargeStateView.setText(armed
                ? "自动充电中：" + low + "% 开电 · " + high + "% 关电"
                : "未武装：在家点「开始充电」或插上充电线自动武装");
        setChip(chipPlug, plug == 1 ? "插座开" : plug == 0 ? "插座关" : "插座未知",
                plug == 1, false);
        setChip(chipArm, armed ? "已武装" : "未武装", armed, false);
        HomeJudge.Verdict v = HomeJudge.lastVerdict(this);
        setChip(chipHome, v.isHome() ? "在家" : v.isAway() ? "离家" : "在家未确认",
                v.isHome(), v.isAway());

        String ssid = NetUtil.currentSsid(this);
        homeView.setText(HomeJudge.homeSummary(this)
                + "\n当前判断：" + v
                + "\n当前WiFi：" + (ssid == null ? "未连接/读不到名称" : ssid));

        JSONObject cfg = Store.loadConfig(this);
        boolean cloudExpired = p.getBoolean("cloud_expired", false);
        qrLoginButton.setText(cloudExpired
                ? "云凭据已过期，点此重新扫码登录" : "扫码登录米家（推荐）");
        boolean homeSet = p.getLong("home_set_at", 0) > 0;
        boolean notifOk = Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        boolean bgLocOk = Build.VERSION.SDK_INT < 29
                || checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean batteryOk = pm != null
                && pm.isIgnoringBatteryOptimizations(getPackageName());
        guideView.setText(
                step(cfg != null, "1. 扫码登录并选充电插座（配置卡片）")
                + step(homeSet, "2. 在家连家里 WiFi，点「设为家里」")
                + step(notifOk, "3. 通知权限（系统设置引导）")
                + step(bgLocOk, "4. 定位选「始终允许」（后台判断在家）")
                + step(batteryOk, "5. 电池白名单 + 自启动（防被系统杀）")
                + "全部完成后，插上充电线或点「开始充电」即可。");
        if (cfg == null) {
            configView.setText("配置：尚未设置。点下面「扫码登录米家」生成二维码，"
                    + "用米家 App 扫一扫确认后选择插座。");
        } else {
            String did = cfg.optString("did", "");
            String tail = did.length() > 4 ? did.substring(did.length() - 4) : did;
            configView.setText("配置：" + cfg.optString("name", "插座")
                    + " · IP " + cfg.optString("localip", "")
                    + (did.isEmpty() ? "" : " · did尾号 " + tail)
                    + " · 云通道" + (new XiaomiCloud(cfg).available()
                            ? (cloudExpired ? "凭据已过期，请重新扫码登录" : "可用")
                            : "无"));
        }
        logView.setText(Store.logText(this));
    }

    private static String step(boolean done, String label) {
        return (done ? "✓ " : "○ ") + label + "\n";
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private void toastUi(String s) {
        handler.post(() -> toast(s));
    }
}
