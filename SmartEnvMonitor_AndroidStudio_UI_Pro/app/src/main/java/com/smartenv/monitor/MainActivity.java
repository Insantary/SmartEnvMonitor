package com.smartenv.monitor;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Space;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.json.JSONObject;
import org.json.JSONArray;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String TAG = "SmartEnvMonitor";
    private static final String DEFAULT_BROKER = "tcp://mqtt.nlecloud.com:1883";
    private static final String DEFAULT_DATA_TOPIC = "/sys/1436690/sadasdadsad/sensor/datas";
    private static final String DEFAULT_CMD_TOPIC = "/sys/1436690/sadasdadsad/sensor/cmd";
    private static final String DEFAULT_USER = "15323416528";
    private static final String DEFAULT_PASS = "123456";
    private static final String DEFAULT_CLIENT_ID = "esp32s3app002";
    private static final String API_BASE = "http://api.nlecloud.com";
    private static final String DEVICE_ID = "1504206";

    // App 直连 ESP32 命令通道（MQTT 优先 + HTTP 备用）
    private static final String CMD_BROKER = "tcp://broker-cn.emqx.io:1883";
    private static final String CMD_TOPIC = "smartenv/sadasdadsad/cmd";
    private static final String CMD_CLIENT_ID = "esp32s3app002_cmd";
    private static final String NLE_CMD_BROKER = "tcp://mqtt.nlecloud.com:1883";
    private static final String NLE_CMD_TOPIC = "/sys/1436690/sadasdadsad/sensor/cmd";
    private static final String NLE_MQTT_USER = "1436690";
    private static final String NLE_MQTT_PASS = "959b6eb62f65449d84805437fb9f9e7e";
    private static final String NLE_CMD_CLIENT_ID = "esp32s3app002_nle_cmd";
    private static final int ESP32_CMD_PORT = 8080;

    private static final int BLUE = Color.rgb(11, 79, 215);
    private static final int BLUE_2 = Color.rgb(94, 155, 255);
    private static final int TEXT = Color.rgb(16, 34, 63);
    private static final int MUTED = Color.rgb(107, 122, 144);
    private static final int GREEN = Color.rgb(15, 165, 90);
    private static final int RED = Color.rgb(227, 58, 58);
    private static final int ORANGE = Color.rgb(245, 158, 11);
    private static final int PURPLE = Color.rgb(124, 58, 237);
    private static final int LINE = Color.rgb(215, 229, 251);
    private static final int BG = Color.rgb(238, 245, 255);

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService cmdWorker = Executors.newSingleThreadExecutor();

    private TextView connDot, connText, lastUpdate, modeText;
    private TextView tempVal, tempState, humVal, humState, lightVal, lightState, smokeVal, smokeState;
    private LinearLayout tempCard, humCard, lightCard, smokeCard, alarmBanner;
    private TextView alarmTitle, alarmDesc, buzzerBadge, tvLog;
    private TextView stepDht, stepLight, stepSmoke, stepCloud;
    private Switch ledSwitch, relaySwitch, autoSwitch;
    private EditText etBroker, etDataTopic, etCmdTopic, etAlarmTopic, etUser, etPass, etTempLimit, etLightLimit, etSmokeLimit;
    private TrendView trendView;

    private MqttClient mqttClient;
    private MqttClient cmdMqttClient;
    private MqttClient nleCmdMqttClient;
    private boolean ledOn = false;
    private boolean relayOn = false;
    private boolean buzzerOn = false;
    private boolean autoMode = true;
    private boolean connected = false;
    private boolean blockSwitch = false;
    private volatile boolean apiPolling = false;
    private long lastControlAt = 0;
    private String accessToken = "";
    private String esp32Ip = "192.168.81.182";  // ESP32 局域网 IP（从云数据动态更新）

    private double temperature = Double.NaN;
    private double humidity = Double.NaN;
    private double light = Double.NaN;
    private double smoke = Double.NaN;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            buildUi();
            loadSettings();
            showDemoData();
        } catch (Throwable t) {
            Log.e(TAG, "onCreate error", t);
            showFallback(t);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        worker.execute(() -> {
            try {
                if (mqttClient != null && mqttClient.isConnected()) mqttClient.disconnect();
            } catch (Exception ignored) {}
        });
        worker.shutdownNow();
        cmdWorker.shutdownNow();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{Color.rgb(247, 251, 255), BG});
        scroll.setBackground(bg);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(14), dp(14), dp(28));
        scroll.addView(root, new ScrollView.LayoutParams(-1, -2));

        LinearLayout topbar = new LinearLayout(this);
        topbar.setOrientation(LinearLayout.HORIZONTAL);
        topbar.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(topbar, matchWrap());

        TextView logo = new TextView(this);
        logo.setText("🌱");
        logo.setTextSize(24);
        logo.setGravity(Gravity.CENTER);
        logo.setBackground(roundGradient(new int[]{BLUE, BLUE_2}, 16));
        logo.setElevation(dp(8));
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(48), dp(48));
        topbar.addView(logo, logoLp);

        LinearLayout brand = new LinearLayout(this);
        brand.setOrientation(LinearLayout.VERTICAL);
        brand.setPadding(dp(12), 0, dp(8), 0);
        topbar.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        TextView title = text("智能环境监测", 23, TEXT, true);
        brand.addView(title, matchWrap());
        TextView sub = text("DHT11 · MQ-2 · 光照 · LED · 继电器 · 蜂鸣器", 12, MUTED, false);
        brand.addView(sub, matchWrap());

        LinearLayout statusPill = pill(Color.WHITE, LINE);
        connDot = new TextView(this);
        connDot.setText("●");
        connDot.setTextSize(18);
        connDot.setTextColor(Color.rgb(148, 163, 184));
        connText = text("未连接", 12, MUTED, true);
        statusPill.addView(connDot);
        statusPill.addView(connText);
        topbar.addView(statusPill, new LinearLayout.LayoutParams(-2, dp(36)));

        LinearLayout dataCard = card();
        root.addView(dataCard, matchMarginTop(16));
        LinearLayout dataHead = rowCenter();
        dataCard.addView(dataHead, matchWrap());
        dataHead.addView(text("📊 实时环境数据", 18, TEXT, true), new LinearLayout.LayoutParams(0, -2, 1));
        lastUpdate = text("等待数据", 12, MUTED, false);
        dataHead.addView(lastUpdate);

        LinearLayout row1 = row();
        dataCard.addView(row1, matchMarginTop(12));
        tempCard = metricCard(row1, "温度 DHT11", "--", "℃", true);
        humCard = metricCard(row1, "湿度 DHT11", "--", "%", true);

        LinearLayout row2 = row();
        dataCard.addView(row2, matchMarginTop(10));
        lightCard = metricCard(row2, "环境光照", "--", "lux", true);
        smokeCard = metricCard(row2, "烟雾 / 可燃气体", "--", "ppm", true);

        alarmBanner = banner(false);
        dataCard.addView(alarmBanner, matchMarginTop(12));
        LinearLayout alarmText = new LinearLayout(this);
        alarmText.setOrientation(LinearLayout.VERTICAL);
        alarmTitle = text("系统正常运行", 15, Color.rgb(7, 94, 53), true);
        alarmDesc = text("未检测到高温、弱光或烟雾报警。", 12, Color.rgb(7, 94, 53), false);
        alarmText.addView(alarmTitle);
        alarmText.addView(alarmDesc, matchMarginTop(2));
        alarmBanner.addView(alarmText, new LinearLayout.LayoutParams(0, -2, 1));
        Button clearLogBtn = smallButton("清空日志", false);
        alarmBanner.addView(clearLogBtn, new LinearLayout.LayoutParams(-2, dp(40)));

        LinearLayout flow1 = row();
        dataCard.addView(flow1, matchMarginTop(12));
        stepDht = flowStep(flow1, "采集温湿度");
        stepLight = flowStep(flow1, "检测光照");
        LinearLayout flow2 = row();
        dataCard.addView(flow2, matchMarginTop(8));
        stepSmoke = flowStep(flow2, "检测烟雾");
        stepCloud = flowStep(flow2, "上传云平台");

        trendView = new TrendView(this);
        FrameLayout trendBox = new FrameLayout(this);
        trendBox.setPadding(dp(8), dp(8), dp(8), dp(8));
        trendBox.setBackground(round(Color.WHITE, LINE, 18));
        trendBox.addView(trendView, new FrameLayout.LayoutParams(-1, -1));
        dataCard.addView(trendBox, heightMarginTop(164, 12));

        LinearLayout controlCard = card();
        root.addView(controlCard, matchMarginTop(14));
        LinearLayout ctlHead = rowCenter();
        controlCard.addView(ctlHead, matchWrap());
        ctlHead.addView(text("🎛️ 设备控制", 18, TEXT, true), new LinearLayout.LayoutParams(0, -2, 1));
        modeText = text("自动运行", 12, GREEN, true);
        ctlHead.addView(modeText);

        LinearLayout ctlRow1 = row();
        controlCard.addView(ctlRow1, matchMarginTop(12));
        ledSwitch = new Switch(this);
        relaySwitch = new Switch(this);
        switchCard(ctlRow1, "板载 RGB / LED", "高温时自动点亮红灯，也可远程手动控制。", ledSwitch);
        switchCard(ctlRow1, "继电器 / 照明", "光照不足时自动吸合继电器，用于开启照明。", relaySwitch);

        LinearLayout ctlRow2 = row();
        controlCard.addView(ctlRow2, matchMarginTop(10));
        autoSwitch = new Switch(this);
        autoSwitch.setChecked(true);
        switchCard(ctlRow2, "自动控制模式", "开启后由 ESP32 按阈值自动控制设备。", autoSwitch);
        LinearLayout buzCard = smallControlCard(ctlRow2);
        LinearLayout bzTop = rowCenter();
        buzCard.addView(bzTop, matchWrap());
        bzTop.addView(text("蜂鸣器报警", 15, TEXT, true), new LinearLayout.LayoutParams(0, -2, 1));
        buzzerBadge = text("关闭", 12, MUTED, true);
        buzzerBadge.setGravity(Gravity.CENTER);
        buzzerBadge.setBackground(round(Color.rgb(234, 242, 255), Color.TRANSPARENT, 99));
        buzzerBadge.setPadding(dp(10), dp(6), dp(10), dp(6));
        bzTop.addView(buzzerBadge);
        buzCard.addView(text("检测到烟雾时自动启动蜂鸣器，并上传报警状态。", 12, MUTED, false), matchMarginTop(8));
        Button muteBtn = smallButton("蜂鸣器消音", true);
        buzCard.addView(muteBtn, heightMarginTop(42, 12));

        etTempLimit = edit("30", "");
        etLightLimit = edit("300", "");
        etSmokeLimit = edit("600", "");

        LinearLayout mqttCard = card();
        root.addView(mqttCard, matchMarginTop(14));
        mqttCard.addView(text("☁️ 云平台 / MQTT 连接", 18, TEXT, true), matchWrap());
        TextView note = text("ESP32 发布数据到数据主题，App 订阅后实时显示；App 控制 LED、继电器和阈值。", 12, MUTED, false);
        mqttCard.addView(note, matchMarginTop(6));
        etBroker = edit(DEFAULT_BROKER, "服务器地址 broker");
        etDataTopic = edit(DEFAULT_DATA_TOPIC, "订阅：ESP32 上传数据");
        etCmdTopic = edit(DEFAULT_CMD_TOPIC, "发布：App 控制命令");
        etAlarmTopic = edit(DEFAULT_DATA_TOPIC, "订阅：报警状态");
        etUser = edit(DEFAULT_USER, "用户名，可留空");
        etPass = edit(DEFAULT_PASS, "密码，可留空");
        mqttCard.addView(label("服务器地址 broker")); mqttCard.addView(etBroker, matchWrap());
        mqttCard.addView(label("ESP32上传数据主题")); mqttCard.addView(etDataTopic, matchWrap());
        mqttCard.addView(label("App下发控制主题")); mqttCard.addView(etCmdTopic, matchWrap());
        mqttCard.addView(label("报警主题")); mqttCard.addView(etAlarmTopic, matchWrap());
        mqttCard.addView(label("用户名，可留空")); mqttCard.addView(etUser, matchWrap());
        mqttCard.addView(label("密码，可留空")); mqttCard.addView(etPass, matchWrap());
        LinearLayout mqttBtns = row();
        mqttCard.addView(mqttBtns, matchMarginTop(12));
        Button connectBtn = button("连接云平台", false);
        Button disconnectBtn = button("断开", true);
        mqttBtns.addView(connectBtn, rowButtonLp());
        mqttBtns.addView(disconnectBtn, rowButtonLp());

        LinearLayout logCard = card();
        root.addView(logCard, matchMarginTop(14));
        logCard.addView(text("📝 运行日志", 18, TEXT, true), matchWrap());
        tvLog = text("等待操作...", 12, Color.rgb(65, 81, 107), false);
        tvLog.setBackground(round(Color.rgb(251, 253, 255), LINE, 18));
        tvLog.setPadding(dp(12), dp(10), dp(12), dp(10));
        logCard.addView(tvLog, matchMarginTop(10));

        setContentView(scroll);

        clearLogBtn.setOnClickListener(v -> tvLog.setText("日志已清空"));
        connectBtn.setOnClickListener(v -> connectCloud());
        disconnectBtn.setOnClickListener(v -> disconnectCloud());
        muteBtn.setOnClickListener(v -> { buzzerOn = false; updateStateViews(); publishRaw("{\"buzzer\":0,\"buzzer_mute\":1}"); log("已发送蜂鸣器消音命令", "控制"); });

        ledSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (blockSwitch) return;
            ledOn = isChecked;
            autoMode = false;
            publishCommand("led", ledOn);
            updateStateViews();
        });
        relaySwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (blockSwitch) return;
            relayOn = isChecked;
            autoMode = false;
            publishCommand("relay", relayOn);
            updateStateViews();
        });
        autoSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (blockSwitch) return;
            lastControlAt = System.currentTimeMillis();
            autoMode = isChecked;
            publishRaw(isChecked ? "{\"mode\":1}" : "{\"mode\":0}");
            log(isChecked ? "已切换为自动运行" : "已切换为手动控制", "模式");
            updateStateViews();
        });
    }

    private void showDemoData() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("temperature", 31.8);
            obj.put("humidity", 58);
            obj.put("light", 220);
            obj.put("smoke", 120);
            obj.put("led", 1);
            obj.put("relay", 1);
            obj.put("buzzer", 0);
            obj.put("alarm", 0);
            handleMqttMessage("demo", obj.toString());
            log("演示数据已刷新：温度偏高，LED提示；光照不足，继电器吸合", "演示");
        } catch (Exception ignored) {}
    }

    private void connectCloud() {
        saveSettings();
        String account = etUser.getText().toString().trim();
        String password = etPass.getText().toString();
        if (account.isEmpty() || password.isEmpty() || "1436195".equals(account) || "1436690".equals(account)) {
            toast("请填写新大陆账号和登录密码，不是项目ID和设备密钥");
            log("连接失败：App读取云平台数据需要新大陆账号登录", "HTTP");
            return;
        }
        apiPolling = false;
        setConnected(false, "连接中");
        log("正在登录新大陆云平台 API", "HTTP");
        worker.execute(() -> {
            try {
                accessToken = loginNleCloud(account, password);
                apiPolling = true;
                ui.post(() -> { setConnected(true, "已连接"); log("登录成功，开始读取设备实时数据", "HTTP"); });
                connectCmdMqtt();
                while (apiPolling) {
                    fetchRealtimeData();
                    Thread.sleep(2000);
                }
            } catch (Exception e) {
                ui.post(() -> { setConnected(false, "连接失败"); log("连接失败：" + e.getMessage(), "HTTP"); });
            }
        });
    }

    private void disconnectCloud() {
        apiPolling = false;
        accessToken = "";
        disconnectCmdMqtt();
        setConnected(false, "已断开");
        log("已断开云平台 API 连接", "HTTP");
    }

    private String loginNleCloud(String account, String password) throws Exception {
        JSONObject body = new JSONObject();
        body.put("Account", account);
        body.put("Password", password);
        body.put("IsRememberMe", true);
        JSONObject res = new JSONObject(httpRequest("POST", API_BASE + "/Users/Login", body.toString(), ""));
        if (res.optInt("Status", 1) != 0) {
            throw new RuntimeException(res.optString("Msg", "登录失败"));
        }
        return res.getJSONObject("ResultObj").getString("AccessToken");
    }

    private void fetchRealtimeData() throws Exception {
        String url = API_BASE + "/Devices/Datas?devIds=" + DEVICE_ID + "&AccessToken=" + urlEncode(accessToken);
        JSONObject res = new JSONObject(httpRequest("GET", url, null, accessToken));
        if (res.optInt("Status", 1) != 0) {
            throw new RuntimeException(res.optString("Msg", "读取实时数据失败"));
        }
        JSONArray devices = res.optJSONArray("ResultObj");
        if (devices == null || devices.length() == 0) return;
        JSONArray datas = devices.getJSONObject(0).optJSONArray("Datas");
        if (datas == null) return;
        JSONObject obj = new JSONObject();
        for (int i = 0; i < datas.length(); i++) {
            JSONObject item = datas.getJSONObject(i);
            obj.put(item.optString("ApiTag"), item.opt("Value"));
        }
        ui.post(() -> handleMqttMessage("NLECloud API", obj.toString()));
    }

    private void publishCloudCommand(String json) {
        worker.execute(() -> {
            try {
                if (accessToken == null || accessToken.isEmpty()) return;
                sendCommandByJson(json);
                ui.post(() -> log("云平台API下发成功", "HTTP"));
            } catch (Exception e) {
                // NLECloud API 命令下发是备用通道，失败不报错（MQTT 已发）
                Log.w(TAG, "NLECloud cmd failed (backup): " + e.getMessage());
            }
        });
    }

    private void sendCommandByJson(String json) throws Exception {
        JSONObject obj = new JSONObject(json);
        if (obj.has("led")) postCmd("led_cmd", obj.optInt("led"));
        if (obj.has("relay")) postCmd("relay_cmd", obj.optInt("relay"));
        if (obj.has("mode")) postCmd("mode", obj.optInt("mode"));
        if (obj.has("buzzer")) postCmd("buzzer_cmd", obj.optInt("buzzer"));
        if (obj.has("buzzer_mute")) postCmd("buzzer_mute", obj.optInt("buzzer_mute"));
        if (obj.has("temp_limit")) postCmd("temp_limit", obj.optDouble("temp_limit"));
        if (obj.has("smoke_limit")) postCmd("smoke_limit", obj.optDouble("smoke_limit"));
    }

    private void postCmd(String apiTag, Object value) throws Exception {
        String url = API_BASE + "/Cmds?deviceId=" + DEVICE_ID + "&apiTag=" + urlEncode(apiTag) + "&AccessToken=" + urlEncode(accessToken);
        JSONObject res = new JSONObject(httpRequest("POST", url, String.valueOf(value), accessToken));
        if (res.optInt("Status", 1) != 0) {
            throw new RuntimeException(apiTag + ":" + res.optString("Msg", "下发失败"));
        }
    }

    private String httpRequest(String method, String urlText, String body, String token) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlText).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setRequestProperty("Content-Type", "application/json");
        if (token != null && !token.isEmpty()) conn.setRequestProperty("AccessToken", token);
        if (body != null) {
            conn.setDoOutput(true);
            OutputStream os = conn.getOutputStream();
            os.write(body.getBytes(StandardCharsets.UTF_8));
            os.close();
        }
        InputStream is = conn.getResponseCode() >= 400 ? conn.getErrorStream() : conn.getInputStream();
        BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        return sb.toString();
    }

    private String urlEncode(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }

    private void connectMqtt() {
        saveSettings();
        String broker = etBroker.getText().toString().trim();
        String dataTopic = etDataTopic.getText().toString().trim();
        String alarmTopic = etAlarmTopic.getText().toString().trim();
        String userName = etUser.getText().toString().trim();
        String password = etPass.getText().toString();
        if (broker.isEmpty() || dataTopic.isEmpty()) {
            toast("请先填写 MQTT 服务器和数据主题");
            return;
        }
        setConnected(false, "连接中");
        log("正在连接：" + broker, "MQTT");
        worker.execute(() -> {
            try {
                if (mqttClient != null && mqttClient.isConnected()) mqttClient.disconnect();
                String clientId = DEFAULT_CLIENT_ID;
                mqttClient = new MqttClient(broker, clientId, new MemoryPersistence());
                MqttConnectOptions options = new MqttConnectOptions();
                options.setAutomaticReconnect(true);
                options.setCleanSession(true);
                options.setConnectionTimeout(8);
                options.setKeepAliveInterval(30);
                if (!userName.isEmpty()) {
                    options.setUserName(userName);
                    options.setPassword(password.toCharArray());
                }
                mqttClient.setCallback(new MqttCallback() {
                    @Override public void connectionLost(Throwable cause) {
                        ui.post(() -> { setConnected(false, "已断开"); log("MQTT 连接断开", "MQTT"); });
                    }
                    @Override public void messageArrived(String topic, MqttMessage message) {
                        String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
                        ui.post(() -> handleMqttMessage(topic, payload));
                    }
                    @Override public void deliveryComplete(IMqttDeliveryToken token) {}
                });
                mqttClient.connect(options);
                mqttClient.subscribe(dataTopic, 0);
                if (!alarmTopic.isEmpty()) mqttClient.subscribe(alarmTopic, 0);
                ui.post(() -> { setConnected(true, "已连接"); log("连接成功，已订阅数据主题", "MQTT"); });
            } catch (Exception e) {
                Log.e(TAG, "connectMqtt error", e);
                ui.post(() -> { setConnected(false, "连接失败"); log("连接失败：" + e.getMessage(), "MQTT"); toast("MQTT连接失败"); });
            }
        });
    }

    private void disconnectMqtt() {
        worker.execute(() -> {
            try {
                if (mqttClient != null && mqttClient.isConnected()) mqttClient.disconnect();
            } catch (Exception ignored) {}
            ui.post(() -> { setConnected(false, "已断开"); log("已断开云平台连接", "MQTT"); });
        });
    }

    // App 直连 MQTT 命令通道（emqx 公共 Broker → ESP32）
    private void connectCmdMqtt() {
        cmdWorker.execute(() -> {
            try {
                if (cmdMqttClient != null && cmdMqttClient.isConnected()) cmdMqttClient.disconnect();
                cmdMqttClient = new MqttClient(CMD_BROKER, CMD_CLIENT_ID, new MemoryPersistence());
                MqttConnectOptions opts = new MqttConnectOptions();
                opts.setCleanSession(true);
                opts.setConnectionTimeout(8);
                opts.setKeepAliveInterval(30);
                cmdMqttClient.connect(opts);
                ui.post(() -> log("命令MQTT已连接：" + CMD_BROKER, "MQTT-CMD"));
            } catch (Exception e) {
                Log.e(TAG, "connectCmdMqtt error", e);
                cmdMqttClient = null;
                ui.post(() -> log("命令MQTT连接失败：" + e.getMessage(), "MQTT-CMD"));
            }
        });
    }

    private void disconnectCmdMqtt() {
        cmdWorker.execute(() -> {
            try { if (cmdMqttClient != null && cmdMqttClient.isConnected()) cmdMqttClient.disconnect(); } catch (Exception ignored) {}
            try { if (nleCmdMqttClient != null && nleCmdMqttClient.isConnected()) nleCmdMqttClient.disconnect(); } catch (Exception ignored) {}
            cmdMqttClient = null;
            nleCmdMqttClient = null;
        });
    }

    private void publishCmdMqtt(String json) {
        cmdWorker.execute(() -> {
            for (int retry = 0; retry < 2; retry++) {
                try {
                    ensureCmdMqttConnectedNow();
                    MqttMessage msg = new MqttMessage(json.getBytes(StandardCharsets.UTF_8));
                    msg.setQos(1);
                    cmdMqttClient.publish(CMD_TOPIC, msg);
                    ui.post(() -> log("命令已发送：" + json, "MQTT"));
                    return;
                } catch (Exception e) {
                    cmdMqttClient = null;
                    if (retry == 1) {
                        ui.post(() -> log("命令发送失败：" + e.getMessage(), "错误"));
                    }
                }
            }
        });
    }

    private void ensureCmdMqttConnectedNow() throws Exception {
        if (cmdMqttClient != null && cmdMqttClient.isConnected()) return;
        cmdMqttClient = new MqttClient(CMD_BROKER, CMD_CLIENT_ID, new MemoryPersistence());
        MqttConnectOptions opts = new MqttConnectOptions();
        opts.setCleanSession(true);
        opts.setConnectionTimeout(3);
        opts.setKeepAliveInterval(20);
        opts.setAutomaticReconnect(true);
        cmdMqttClient.connect(opts);
    }

    private void ensureNleCmdMqttConnectedNow() throws Exception {
        if (nleCmdMqttClient != null && nleCmdMqttClient.isConnected()) return;
        nleCmdMqttClient = new MqttClient(NLE_CMD_BROKER, NLE_CMD_CLIENT_ID, new MemoryPersistence());
        MqttConnectOptions opts = new MqttConnectOptions();
        opts.setCleanSession(true);
        opts.setConnectionTimeout(8);
        opts.setKeepAliveInterval(30);
        opts.setUserName(NLE_MQTT_USER);
        opts.setPassword(NLE_MQTT_PASS.toCharArray());
        nleCmdMqttClient.connect(opts);
    }

    private void handleMqttMessage(String topic, String payload) {
        log("收到 " + topic + "：" + payload, "数据");
        try {
            JSONObject obj = new JSONObject(payload);
            if (obj.has("datas") && obj.opt("datas") instanceof JSONObject) {
                obj = obj.getJSONObject("datas");
            }
            boolean keepLocalControl = !autoMode || System.currentTimeMillis() - lastControlAt < 5000;
            if (obj.has("temperature")) temperature = obj.optDouble("temperature");
            if (obj.has("temp")) temperature = obj.optDouble("temp");
            if (obj.has("humidity")) humidity = obj.optDouble("humidity");
            if (obj.has("humi")) humidity = obj.optDouble("humi");
            if (obj.has("light_value")) light = obj.optDouble("light_value");
            else if (obj.has("light")) light = obj.optDouble("light");
            if (obj.has("lux")) light = obj.optDouble("lux");
            if (obj.has("smoke_value")) smoke = obj.optDouble("smoke_value");
            else if (obj.has("smoke")) smoke = obj.optDouble("smoke");
            if (obj.has("gas")) smoke = obj.optDouble("gas");
            if (!keepLocalControl && obj.has("led")) ledOn = obj.optInt("led") == 1 || obj.optBoolean("led");
            if (!keepLocalControl && obj.has("relay")) relayOn = obj.optInt("relay") == 1 || obj.optBoolean("relay");
            if (!keepLocalControl && obj.has("buzzer")) buzzerOn = obj.optInt("buzzer") == 1 || obj.optBoolean("buzzer");
            // Keep the App mode switch controlled by the user. Cloud mode can
            // be stale for a few seconds and must not flip auto/manual back.
            if (obj.has("alarm")) buzzerOn = obj.optInt("alarm") == 1 || obj.optBoolean("alarm") || buzzerOn;
            if (obj.has("esp32_ip") && obj.optString("esp32_ip").length() > 0) esp32Ip = obj.optString("esp32_ip");
            updateStateViews();
        } catch (Exception e) {
            log("数据解析失败，请检查 JSON 格式", "错误");
        }
    }

    private void updateStateViews() {
        double tempLimit = parse(etTempLimit, 30);
        double lightLimit = parse(etLightLimit, 300);
        double smokeLimit = parse(etSmokeLimit, 600);

        boolean tempWarn = !Double.isNaN(temperature) && temperature >= tempLimit;
        boolean lightWarn = !Double.isNaN(light) && light < lightLimit;
        boolean smokeWarn = !Double.isNaN(smoke) && smoke >= smokeLimit;
        boolean alarm = smokeWarn || buzzerOn;

        tempVal.setText(Double.isNaN(temperature) ? "--" : String.format(Locale.CHINA, "%.1f", temperature));
        humVal.setText(Double.isNaN(humidity) ? "--" : String.format(Locale.CHINA, "%.0f", humidity));
        lightVal.setText(Double.isNaN(light) ? "--" : String.format(Locale.CHINA, "%.0f", light));
        smokeVal.setText(Double.isNaN(smoke) ? "--" : String.format(Locale.CHINA, "%.0f", smoke));

        tempState.setText(tempWarn ? "高温提示" : "正常");
        humState.setText("环境湿度");
        lightState.setText(lightWarn ? "光照不足" : "正常");
        smokeState.setText(alarm ? "检测到异常" : "正常");

        applyMetricStyle(tempCard, tempWarn ? ORANGE : BLUE, tempWarn ? Color.rgb(255, 250, 240) : Color.WHITE);
        applyMetricStyle(humCard, BLUE, Color.WHITE);
        applyMetricStyle(lightCard, lightWarn ? ORANGE : BLUE, lightWarn ? Color.rgb(255, 250, 240) : Color.WHITE);
        applyMetricStyle(smokeCard, alarm ? RED : BLUE, alarm ? Color.rgb(255, 245, 245) : Color.WHITE);
        tempState.setTextColor(tempWarn ? ORANGE : GREEN);
        lightState.setTextColor(lightWarn ? ORANGE : GREEN);
        smokeState.setTextColor(alarm ? RED : GREEN);

        if (alarm) {
            alarmBanner.setBackground(round(Color.rgb(255, 244, 244), Color.rgb(250, 190, 190), 18));
            alarmTitle.setText("烟雾 / 可燃气体报警");
            alarmTitle.setTextColor(Color.rgb(159, 29, 29));
            alarmDesc.setText("蜂鸣器已触发，报警状态已上传云平台。");
            alarmDesc.setTextColor(Color.rgb(159, 29, 29));
        } else if (tempWarn || lightWarn) {
            alarmBanner.setBackground(round(Color.rgb(255, 248, 232), Color.rgb(255, 218, 160), 18));
            alarmTitle.setText("环境需要处理");
            alarmTitle.setTextColor(Color.rgb(146, 78, 0));
            alarmDesc.setText((tempWarn ? "温度过高，LED 高温提示。" : "") + (lightWarn ? " 光照不足，继电器吸合。" : ""));
            alarmDesc.setTextColor(Color.rgb(146, 78, 0));
        } else {
            alarmBanner.setBackground(round(Color.rgb(240, 255, 247), Color.rgb(186, 235, 210), 18));
            alarmTitle.setText("系统正常运行");
            alarmTitle.setTextColor(Color.rgb(7, 94, 53));
            alarmDesc.setText("未检测到高温、弱光或烟雾报警。");
            alarmDesc.setTextColor(Color.rgb(7, 94, 53));
        }

        applyFlow(stepDht, !Double.isNaN(temperature), false);
        applyFlow(stepLight, !Double.isNaN(light), lightWarn);
        applyFlow(stepSmoke, !Double.isNaN(smoke), alarm);
        applyFlow(stepCloud, connected, false);

        blockSwitch = true;
        ledSwitch.setChecked(ledOn);
        relaySwitch.setChecked(relayOn);
        autoSwitch.setChecked(autoMode);
        blockSwitch = false;
        modeText.setText(autoMode ? "自动运行" : "手动控制");
        modeText.setTextColor(autoMode ? GREEN : ORANGE);
        buzzerBadge.setText(alarm ? "报警" : "关闭");
        buzzerBadge.setTextColor(alarm ? RED : MUTED);
        buzzerBadge.setBackground(round(alarm ? Color.rgb(255, 235, 235) : Color.rgb(234, 242, 255), Color.TRANSPARENT, 99));

        lastUpdate.setText(new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date()));
        if (!Double.isNaN(temperature)) trendView.addPoint((float) temperature);
    }

    private void publishThresholds() {
        String json = String.format(Locale.CHINA, "{\"temp_limit\":%.1f,\"light_limit\":%.0f,\"smoke_limit\":%.0f}", parse(etTempLimit, 30), parse(etLightLimit, 300), parse(etSmokeLimit, 600));
        publishRaw(json);
        log("已下发阈值：" + json, "控制");
    }

    private void publishCommand(String device, boolean value) {
        lastControlAt = System.currentTimeMillis();
        autoMode = false;
        String json = "{\"mode\":0,\"" + device + "\":" + (value ? 1 : 0) + "}";
        publishRaw(json);
        log("已切换手动控制：" + device + "=" + (value ? "ON" : "OFF"), "控制");
    }

    private void publishRaw(String json) {
        lastControlAt = System.currentTimeMillis();
        // 唯一命令通道：emqx 公共 MQTT Broker
        publishCmdMqtt(json);
    }

    private void postLocalEsp32Command(String json) throws Exception {
        if (esp32Ip == null || esp32Ip.trim().isEmpty()) {
            throw new RuntimeException("ESP32 IP为空，请先等待实时数据刷新");
        }
        httpRequest("POST", "http://" + esp32Ip.trim() + ":8080/", json, "");
    }

    private void setConnected(boolean ok, String text) {
        connected = ok;
        connText.setText(text);
        connText.setTextColor(ok ? GREEN : ("连接失败".equals(text) || "已断开".equals(text) ? RED : MUTED));
        connDot.setTextColor(ok ? GREEN : ("连接失败".equals(text) || "已断开".equals(text) ? RED : Color.rgb(148, 163, 184)));
        applyFlow(stepCloud, ok, false);
    }

    private void loadSettings() {
        SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
        String broker = sp.getString("broker", DEFAULT_BROKER);
        String data = sp.getString("data", DEFAULT_DATA_TOPIC);
        String cmd = sp.getString("cmd", DEFAULT_CMD_TOPIC);
        String alarm = sp.getString("alarm", DEFAULT_DATA_TOPIC);
        String user = sp.getString("user", DEFAULT_USER);
        String pass = sp.getString("pass", DEFAULT_PASS);
        if (broker.contains("broker.emqx.io")) broker = DEFAULT_BROKER;
        if (data.startsWith("smart/")) data = DEFAULT_DATA_TOPIC;
        if (cmd.startsWith("smart/")) cmd = DEFAULT_CMD_TOPIC;
        if (alarm.startsWith("smart/")) alarm = DEFAULT_DATA_TOPIC;
        if (user.isEmpty() || "1436195".equals(user) || "1436690".equals(user)) user = DEFAULT_USER;
        if (pass.isEmpty() || pass.length() == 32 || pass.length() == 33) pass = DEFAULT_PASS;
        etBroker.setText(broker);
        etDataTopic.setText(data);
        etCmdTopic.setText(cmd);
        etAlarmTopic.setText(alarm);
        etUser.setText(user);
        etPass.setText(pass);
    }

    private void saveSettings() {
        getSharedPreferences("cfg", MODE_PRIVATE).edit()
                .putString("broker", etBroker.getText().toString().trim())
                .putString("data", etDataTopic.getText().toString().trim())
                .putString("cmd", etCmdTopic.getText().toString().trim())
                .putString("alarm", etAlarmTopic.getText().toString().trim())
                .putString("user", etUser.getText().toString().trim())
                .putString("pass", etPass.getText().toString())
                .apply();
    }

    private void showFallback(Throwable t) {
        TextView tv = new TextView(this);
        tv.setText("智能环境监测\n启动时发生异常：\n" + t.getClass().getSimpleName() + "\n" + t.getMessage());
        tv.setTextSize(18);
        tv.setTextColor(RED);
        tv.setPadding(dp(20), dp(40), dp(20), dp(20));
        setContentView(tv);
    }

    private LinearLayout metricCard(LinearLayout parent, String label, String value, String unit, boolean weight) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(12), dp(12), dp(12), dp(12));
        c.setMinimumHeight(dp(122));
        c.setBackground(round(Color.WHITE, LINE, 18));
        TextView lab = text(label, 12, MUTED, true);
        LinearLayout valRow = new LinearLayout(this);
        valRow.setOrientation(LinearLayout.HORIZONTAL);
        valRow.setGravity(Gravity.BOTTOM);
        TextView val = text(value, 30, TEXT, true);
        TextView uni = text(unit, 13, MUTED, true);
        uni.setPadding(dp(3), 0, 0, dp(5));
        valRow.addView(val);
        valRow.addView(uni);
        TextView st = text("--", 12, GREEN, true);
        c.addView(lab, matchWrap());
        c.addView(valRow, matchMarginTop(12));
        c.addView(st, matchMarginTop(3));
        parent.addView(c, weight ? rowButtonLp() : matchWrap());
        if (label.startsWith("温度")) { tempVal = val; tempState = st; }
        else if (label.startsWith("湿度")) { humVal = val; humState = st; }
        else if (label.startsWith("环境")) { lightVal = val; lightState = st; }
        else { smokeVal = val; smokeState = st; }
        return c;
    }

    private void switchCard(LinearLayout parent, String title, String desc, Switch sw) {
        LinearLayout c = smallControlCard(parent);
        LinearLayout top = rowCenter();
        top.addView(text(title, 15, TEXT, true), new LinearLayout.LayoutParams(0, -2, 1));
        sw.setText("");
        top.addView(sw);
        c.addView(top, matchWrap());
        c.addView(text(desc, 12, MUTED, false), matchMarginTop(8));
    }

    private LinearLayout smallControlCard(LinearLayout parent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(13), dp(13), dp(13), dp(13));
        c.setMinimumHeight(dp(134));
        c.setBackground(roundGradient(new int[]{Color.WHITE, Color.rgb(248, 251, 255)}, 18));
        parent.addView(c, rowButtonLp());
        return c;
    }

    private EditText thresholdBox(LinearLayout parent, String title, String value) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(8), dp(8), dp(8), dp(8));
        box.setBackground(round(Color.WHITE, LINE, 16));
        TextView lab = text(title, 11, MUTED, true);
        EditText e = edit(value, title);
        box.addView(lab);
        box.addView(e, matchMarginTop(6));
        parent.addView(box, rowButtonLp());
        return e;
    }

    private TextView flowStep(LinearLayout parent, String s) {
        TextView tv = text(s, 12, Color.rgb(36, 65, 97), true);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(6), dp(10), dp(6), dp(10));
        tv.setBackground(round(Color.WHITE, LINE, 15));
        parent.addView(tv, rowButtonLp());
        return tv;
    }

    private void applyFlow(TextView tv, boolean ok, boolean warn) {
        if (tv == null) return;
        if (warn) tv.setBackground(round(Color.rgb(255, 244, 244), Color.rgb(245, 190, 190), 15));
        else if (ok) tv.setBackground(round(Color.rgb(240, 255, 247), Color.rgb(185, 230, 208), 15));
        else tv.setBackground(round(Color.WHITE, LINE, 15));
    }

    private void applyMetricStyle(LinearLayout card, int accent, int fill) {
        if (card != null) card.setBackground(round(fill, blend(accent, Color.WHITE, 0.62f), 18));
    }

    private int blend(int fg, int bg, float amount) {
        int r = (int)(Color.red(fg) * amount + Color.red(bg) * (1 - amount));
        int g = (int)(Color.green(fg) * amount + Color.green(bg) * (1 - amount));
        int b = (int)(Color.blue(fg) * amount + Color.blue(bg) * (1 - amount));
        return Color.rgb(r, g, b);
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(16), dp(16), dp(16), dp(16));
        l.setBackground(round(Color.argb(232, 255, 255, 255), LINE, 22));
        l.setElevation(dp(4));
        return l;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private LinearLayout rowCenter() {
        LinearLayout l = row();
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private LinearLayout pill(int fill, int stroke) {
        LinearLayout p = rowCenter();
        p.setPadding(dp(10), 0, dp(12), 0);
        p.setBackground(round(fill, stroke, 999));
        return p;
    }

    private LinearLayout banner(boolean warn) {
        LinearLayout l = rowCenter();
        l.setPadding(dp(14), dp(13), dp(14), dp(13));
        l.setBackground(round(warn ? Color.rgb(255, 244, 244) : Color.rgb(240, 255, 247), warn ? Color.rgb(245, 190, 190) : Color.rgb(185, 230, 208), 18));
        return l;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setIncludeFontPadding(true);
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return t;
    }

    private TextView label(String s) {
        TextView t = text(s, 12, MUTED, true);
        t.setPadding(0, dp(10), 0, dp(5));
        return t;
    }

    private EditText edit(String s, String hint) {
        EditText e = new EditText(this);
        e.setText(s);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextSize(13);
        e.setTextColor(TEXT);
        e.setHintTextColor(Color.rgb(150, 164, 184));
        e.setBackground(round(Color.WHITE, LINE, 14));
        e.setPadding(dp(12), 0, dp(12), 0);
        e.setMinHeight(dp(44));
        return e;
    }

    private Button button(String s, boolean secondary) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        b.setAllCaps(false);
        b.setTextColor(secondary ? BLUE : Color.WHITE);
        b.setBackground(secondary ? ripple(Color.rgb(234, 242, 255), BLUE, 14) : ripple(BLUE, Color.WHITE, 14));
        return b;
    }

    private Button smallButton(String s, boolean danger) {
        Button b = button(s, !danger);
        if (danger) {
            b.setTextColor(Color.WHITE);
            b.setBackground(ripple(RED, Color.WHITE, 14));
        }
        b.setTextSize(12);
        return b;
    }

    private GradientDrawable round(int fill, int stroke, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radius));
        if (stroke != Color.TRANSPARENT) g.setStroke(dp(1), stroke);
        return g;
    }

    private GradientDrawable roundGradient(int[] colors, int radius) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors);
        g.setCornerRadius(dp(radius));
        return g;
    }

    private RippleDrawable ripple(int fill, int ripple, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(Color.argb(60, Color.red(ripple), Color.green(ripple), Color.blue(ripple))), round(fill, Color.TRANSPARENT, radius), null);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(-1, -2);
    }

    private LinearLayout.LayoutParams matchMarginTop(int topDp) {
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(topDp);
        return lp;
    }

    private LinearLayout.LayoutParams heightMarginTop(int hDp, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(hDp));
        lp.topMargin = dp(topDp);
        return lp;
    }

    private LinearLayout.LayoutParams rowButtonLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.leftMargin = dp(4);
        lp.rightMargin = dp(4);
        return lp;
    }

    private double parse(EditText e, double def) {
        try { return Double.parseDouble(e.getText().toString().trim()); } catch (Exception ex) { return def; }
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    private void log(String s, String tag) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date());
        if (tvLog != null) tvLog.setText(time + "  [" + tag + "]  " + s + "\n" + tvLog.getText());
    }

    private void log(String s) { log(s, "系统"); }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    public static class TrendView extends View {
        private final List<Float> points = new ArrayList<>();
        private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

        public TrendView(android.content.Context ctx) {
            super(ctx);
            grid.setColor(Color.rgb(225, 235, 250));
            grid.setStrokeWidth(1f);
            line.setColor(BLUE);
            line.setStrokeWidth(5f);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeCap(Paint.Cap.ROUND);
            line.setStrokeJoin(Paint.Join.ROUND);
            fill.setColor(Color.argb(35, 11, 79, 215));
            fill.setStyle(Paint.Style.FILL);
            text.setColor(MUTED);
            text.setTextSize(26f);
        }

        public void addPoint(float value) {
            points.add(value);
            while (points.size() > 24) points.remove(0);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            int left = 10, right = w - 10, top = 16, bottom = h - 22;
            for (int i = 0; i < 4; i++) {
                float y = top + (bottom - top) * i / 3f;
                canvas.drawLine(left, y, right, y, grid);
            }
            canvas.drawText("温度趋势", left + 6, h - 4, text);
            if (points.size() < 2) return;
            float min = Float.MAX_VALUE, max = -Float.MAX_VALUE;
            for (float p : points) { min = Math.min(min, p); max = Math.max(max, p); }
            if (max - min < 1f) { max += 1f; min -= 1f; }
            Path p = new Path();
            Path area = new Path();
            for (int i = 0; i < points.size(); i++) {
                float x = left + (right - left) * i / Math.max(1f, points.size() - 1f);
                float y = bottom - (points.get(i) - min) / (max - min) * (bottom - top);
                if (i == 0) { p.moveTo(x, y); area.moveTo(x, bottom); area.lineTo(x, y); }
                else { p.lineTo(x, y); area.lineTo(x, y); }
            }
            area.lineTo(right, bottom);
            area.close();
            canvas.drawPath(area, fill);
            canvas.drawPath(p, line);
        }
    }
}
