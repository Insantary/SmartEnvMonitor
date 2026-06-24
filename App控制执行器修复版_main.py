import network
import time
import json
import socket
import neopixel
try:
    import _thread
except Exception:
    _thread = None
from machine import Pin, ADC

try:
    import dht
except Exception:
    dht = None

from umqtt.simple import MQTTClient


# =========================
# WiFi / NLECloud
# =========================
WIFI_SSID = "HONOR"
WIFI_PASSWORD = "12345678"

MQTT_SERVER = "mqtt.nlecloud.com"
MQTT_PORT = 1883
MQTT_CLIENT_ID = "sadasdadsad"
MQTT_USERNAME = "1436690"
MQTT_PASSWORD = "959b6eb62f65449d84805437fb9f9e7e"
PROJECT_ID = "1436690"
DEVICE_TAG = "sadasdadsad"

MQTT_TOPIC_PUB = b"/sys/1436690/sadasdadsad/sensor/datas"
MQTT_TOPIC_SUB = b"/sys/1436690/sadasdadsad/sensor/cmd"

# 同时订阅所有可能的命令主题，确保收到 NLECloud 下发的命令
CMD_TOPICS = [
    b"/sys/1436690/sadasdadsad/sensor/cmd",
    b"/sys/1436690/sadasdadsad/cmd",
    b"/sys/1436690/sadasdadsad/command",
    b"/sys/1436690/sadasdadsad/control",
]

# =========================
# App 直连 MQTT 命令通道（NLECloud 不转发命令，用公共 MQTT Broker）
# =========================
CMD_MQTT_SERVER = "broker-cn.emqx.io"
CMD_MQTT_PORT = 1883
CMD_MQTT_TOPIC = b"smartenv/sadasdadsad/cmd"

# =========================
# 本地 HTTP 命令服务（App 直连 ESP32 IP 下发控制命令）
# =========================
HTTP_CMD_PORT = 8080


# =========================
# Pins
# =========================
DHT_PIN = 4
RELAY_PIN = 5
BUZZER_PIN = 6
LIGHT_PIN = 15
MQ2_AO_PIN = 7
LED_PIN = 48


# =========================
# Logic config
# =========================
TEMP_LIMIT = 30.0
SMOKE_ALARM_PPM = 300
LIGHT_DARK_LEVEL = 0
LIGHT_LIMIT = 300
RELAY_ACTIVE_LEVEL = 0
BUZZER_ACTIVE_LEVEL = 1
SAMPLE_INTERVAL = 2

MODE_AUTO = 1
MODE_MANUAL = 0


# =========================
# Hardware init
# =========================
dht_sensor = dht.DHT11(Pin(DHT_PIN)) if dht else None
relay = Pin(RELAY_PIN, Pin.OUT)
buzzer = Pin(BUZZER_PIN, Pin.OUT)
rgb = neopixel.NeoPixel(Pin(LED_PIN, Pin.OUT), 1)
led_state = 0

light_adc = ADC(Pin(LIGHT_PIN))
light_adc.atten(ADC.ATTN_11DB)
light_adc.width(ADC.WIDTH_12BIT)

mq2_adc = ADC(Pin(MQ2_AO_PIN))
mq2_adc.atten(ADC.ATTN_11DB)
mq2_adc.width(ADC.WIDTH_12BIT)


# =========================
# Runtime state
# =========================
wifi_obj = None
mqtt_client = None
cmd_mqtt_client = None  # App 直连 MQTT 命令通道
auto_mode = True
alarm_mute = False
msg_id = 1
http_server_started = False  # HTTP 命令服务启动标志

last_temp = 0.0
last_humi = 0


def log(level, *args):
    print("[{}]".format(level), *args)


def set_relay(on):
    relay.value(RELAY_ACTIVE_LEVEL if on else 1 - RELAY_ACTIVE_LEVEL)


def set_buzzer(on):
    buzzer.value(BUZZER_ACTIVE_LEVEL if on else 1 - BUZZER_ACTIVE_LEVEL)


def set_led(on):
    global led_state
    led_state = 1 if on else 0
    rgb[0] = (255, 0, 0) if on else (0, 0, 0)
    rgb.write()


def get_relay_state():
    return 1 if relay.value() == RELAY_ACTIVE_LEVEL else 0


def get_buzzer_state():
    return 1 if buzzer.value() == BUZZER_ACTIVE_LEVEL else 0


def get_led_state():
    return led_state


def is_temp_alarm(temp):
    return temp >= TEMP_LIMIT


def init_outputs():
    set_led(False)
    set_relay(False)
    set_buzzer(False)
    # WS2812 startup self-test: red blink once, then off.
    set_led(True)
    time.sleep_ms(200)
    set_led(False)


def wifi_connect():
    global wifi_obj

    log("INFO", "WiFi connect:", WIFI_SSID)
    wifi_obj = network.WLAN(network.STA_IF)

    try:
        if wifi_obj.active():
            wifi_obj.disconnect()
            wifi_obj.active(False)
            time.sleep(1)
    except Exception as e:
        log("WARN", "WiFi reset warning:", e)

    wifi_obj.active(True)
    time.sleep(1)

    if wifi_obj.isconnected():
        log("OK", "WiFi already connected:", wifi_obj.ifconfig())
        return True

    try:
        wifi_obj.connect(WIFI_SSID, WIFI_PASSWORD)
    except OSError as e:
        log("ERROR", "WiFi connect start failed:", e)
        return False

    for left in range(20, 0, -1):
        if wifi_obj.isconnected():
            log("OK", "WiFi connected:", wifi_obj.ifconfig())
            return True
        log("INFO", "WiFi connecting, left:", left, "status:", wifi_obj.status())
        time.sleep(1)

    log("ERROR", "WiFi connect timeout")
    return False


def ensure_wifi():
    if wifi_obj is None or not wifi_obj.isconnected():
        return wifi_connect()
    return True


def mqtt_callback(topic, msg):
    global auto_mode, alarm_mute, TEMP_LIMIT, SMOKE_ALARM_PPM, LIGHT_LIMIT

    log("INFO", "MQTT cmd topic:", topic)
    log("INFO", "MQTT cmd msg:", msg)
    try:
        data = json.loads(msg)
    except Exception as e:
        log("ERROR", "MQTT cmd json error:", e)
        return

    # Support simple commands and NLECloud executor commands, for example:
    # {"apiTag":"led","data":1}, {"apitag":"relay","value":0}.
    cmd_tag = data.get("apitag", data.get("apiTag", data.get("ApiTag", None)))
    cmd_value = data.get("data", data.get("value", data.get("Value", None)))
    if cmd_tag is not None and cmd_value is not None:
        data = {cmd_tag: cmd_value}

    threshold_changed = False

    if "mode" in data:
        mode_value = data["mode"]
        if mode_value == "auto":
            auto_mode = True
        elif mode_value == "manual":
            auto_mode = False
        else:
            auto_mode = True if int(mode_value) == MODE_AUTO else False
        log("OK", "mode:", MODE_AUTO if auto_mode else MODE_MANUAL)

    if "temp_limit" in data:
        TEMP_LIMIT = float(data["temp_limit"])
        threshold_changed = True
        log("OK", "temp_limit:", TEMP_LIMIT)
    elif "tempLimit" in data:
        TEMP_LIMIT = float(data["tempLimit"])
        threshold_changed = True
        log("OK", "temp_limit:", TEMP_LIMIT)

    if "smoke_limit" in data:
        SMOKE_ALARM_PPM = int(float(data["smoke_limit"]))
        threshold_changed = True
        log("OK", "smoke_limit:", SMOKE_ALARM_PPM)
    elif "smokeLimit" in data:
        SMOKE_ALARM_PPM = int(float(data["smokeLimit"]))
        threshold_changed = True
        log("OK", "smoke_limit:", SMOKE_ALARM_PPM)

    if "light_limit" in data:
        LIGHT_LIMIT = int(float(data["light_limit"]))
        threshold_changed = True
        log("OK", "light_limit:", LIGHT_LIMIT)
    elif "lightLimit" in data:
        LIGHT_LIMIT = int(float(data["lightLimit"]))
        threshold_changed = True
        log("OK", "light_limit:", LIGHT_LIMIT)

    if "buzzer_mute" in data:
        alarm_mute = True if int(data["buzzer_mute"]) == 1 else False
        if alarm_mute:
            set_buzzer(False)
        log("OK", "buzzer_mute:", 1 if alarm_mute else 0)
    elif threshold_changed and alarm_mute:
        alarm_mute = False
        log("OK", "buzzer_mute cleared by threshold update")

    if "led_cmd" in data:
        data["led"] = data["led_cmd"]
    if "relay_cmd" in data:
        data["relay"] = data["relay_cmd"]
    if "buzzer_cmd" in data:
        data["buzzer"] = data["buzzer_cmd"]

    has_manual_cmd = ("led" in data) or ("relay" in data) or ("buzzer" in data)
    if has_manual_cmd:
        auto_mode = False
        log("OK", "executor command received, switch to manual mode")

    if "led" in data:
        set_led(int(data["led"]) == 1)
        log("OK", "manual led:", get_led_state())
    if "relay" in data:
        set_relay(int(data["relay"]) == 1)
        log("OK", "manual relay:", get_relay_state())
    if "buzzer" in data:
        set_buzzer(int(data["buzzer"]) == 1)
        log("OK", "manual buzzer:", get_buzzer_state())


def mqtt_connect():
    global mqtt_client

    log("INFO", "MQTT connect:", MQTT_SERVER, MQTT_PORT)
    mqtt_client = MQTTClient(
        client_id=MQTT_CLIENT_ID,
        server=MQTT_SERVER,
        port=MQTT_PORT,
        user=MQTT_USERNAME,
        password=MQTT_PASSWORD,
        keepalive=60,
    )
    mqtt_client.set_callback(mqtt_callback)
    mqtt_client.connect()
    # 同时订阅多个可能的命令主题，确保收到 NLECloud 下发的命令
    for topic in CMD_TOPICS:
        mqtt_client.subscribe(topic)
    log("OK", "MQTT connected, subs:", CMD_TOPICS)
    return mqtt_client


def ensure_mqtt():
    global mqtt_client
    if mqtt_client is None:
        return mqtt_connect()
    return mqtt_client


# ==================== App 直连 MQTT 命令通道 ====================
def connect_cmd_mqtt():
    """连接命令 MQTT Broker（公共 Broker，用于接收 App 控制命令）"""
    global cmd_mqtt_client
    try:
        cmd_mqtt_client = MQTTClient(
            client_id=MQTT_CLIENT_ID + "_cmd",
            server=CMD_MQTT_SERVER,
            port=CMD_MQTT_PORT,
            keepalive=60,
        )
        cmd_mqtt_client.set_callback(mqtt_callback)
        cmd_mqtt_client.connect()
        cmd_mqtt_client.subscribe(CMD_MQTT_TOPIC)
        log("OK", "CMD MQTT connected:", CMD_MQTT_SERVER, "sub:", CMD_MQTT_TOPIC)
        return True
    except Exception as e:
        log("WARN", "CMD MQTT connect failed:", e, "(App commands via public broker)")
        cmd_mqtt_client = None
        return False


def ensure_cmd_mqtt():
    """保持命令 MQTT 连接（断线自动重连）"""
    global cmd_mqtt_client
    if cmd_mqtt_client is None:
        return connect_cmd_mqtt()
    return True


# ==================== 本地 HTTP 命令服务 ====================
def http_cmd_server():
    """在 ESP32 上监听 HTTP 端口，接收 App 直连下发的 JSON 命令"""
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(('0.0.0.0', HTTP_CMD_PORT))
        s.listen(2)
        s.settimeout(5)  # 5 秒超时，方便线程退出
        log("OK", "HTTP cmd server started on port", HTTP_CMD_PORT)
    except Exception as e:
        log("ERROR", "HTTP server start failed:", e)
        return

    while True:
        try:
            conn, addr = s.accept()
            conn.settimeout(3)
            data = conn.recv(1024).decode('utf-8', 'ignore')
            conn.send(b'HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{"ok":1}')
            conn.close()

            # 提取 HTTP body（JSON 命令）
            idx = data.find('\r\n\r\n')
            if idx > 0:
                body = data[idx + 4:].strip()
                log("INFO", "HTTP cmd from", addr[0], ":", body)
                try:
                    mqtt_callback(b"/http_cmd", body.encode('utf-8'))
                except Exception as e:
                    log("ERROR", "HTTP cmd process failed:", e)
        except OSError:
            continue
        except Exception as e:
            log("ERROR", "HTTP server loop:", e)
            continue


def read_dht11():
    global last_temp, last_humi

    if not dht_sensor:
        return last_temp, last_humi

    try:
        dht_sensor.measure()
        last_temp = float(dht_sensor.temperature())
        last_humi = int(dht_sensor.humidity())
    except Exception as e:
        log("WARN", "DHT11 read failed, keep last:", e)
    return last_temp, last_humi


def read_light():
    raw = 0
    for _ in range(8):
        raw += light_adc.read()
        time.sleep_ms(5)
    raw = raw // 8

    # 光敏模块 AO：电压通常会随光照变化。这里做毕业设计显示用的近似 lux 映射。
    light_value = int(raw * 1000 / 4095)
    light_state = 1 if light_value >= LIGHT_LIMIT else 0
    return light_state, light_value


def adc_read_avg(count=12):
    total = 0
    for _ in range(count):
        total += mq2_adc.read()
        time.sleep_ms(8)
    return total // count


def mq2_adc_to_ppm(adc_raw):
    # Graduation-demo conversion: map AO voltage to a readable ppm value.
    # For real gas measurement, MQ-2 needs calibration with Rs/R0 curves.
    voltage = adc_raw * 3.3 / 4095
    if voltage <= 0.10:
        ppm = 80
    elif voltage <= 0.30:
        ppm = 80 + (voltage - 0.10) * 200
    else:
        ppm = 120 + (voltage - 0.30) * 480
    if ppm < 0:
        ppm = 0
    if ppm > 9999:
        ppm = 9999
    return int(ppm), round(voltage, 3)


def read_smoke():
    raw = adc_read_avg()
    ppm, voltage = mq2_adc_to_ppm(raw)
    smoke_state = 1 if ppm >= SMOKE_ALARM_PPM else 0
    return smoke_state, ppm, raw, voltage


def build_payload():
    temp, humi = read_dht11()
    light, light_value = read_light()
    smoke, smoke_value, mq2_raw, mq2_voltage = read_smoke()
    return {
        "temperature": temp,
        "humidity": humi,
        "light_value": light_value,
        "light": light,
        "smoke_value": smoke_value,
        "smoke": smoke,
        "led": get_led_state(),
        "relay": get_relay_state(),
        "buzzer": get_buzzer_state(),
        "buzzer_alarm": get_buzzer_state(),
        "alarm": smoke,
        "mode": MODE_AUTO if auto_mode else MODE_MANUAL,
        "esp32_ip": wifi_obj.ifconfig()[0] if wifi_obj else "",
        "_mq2_raw": mq2_raw,
        "_mq2_voltage": mq2_voltage,
    }


def auto_control(payload):
    temp_alarm = is_temp_alarm(payload["temperature"])
    set_led(temp_alarm)
    set_relay(payload["light"] == 0)
    set_buzzer(temp_alarm and not alarm_mute)


def nle_payload(payload):
    # Only send sensor identifiers created on NLECloud.
    return {
        "temperature": payload["temperature"],
        "humidity": payload["humidity"],
        "light_value": payload["light_value"],
        "light": payload["light"],
        "smoke_value": payload["smoke_value"],
        "smoke": payload["smoke"],
        "led": payload["led"],
        "led_cmd": payload["led"],
        "relay": payload["relay"],
        "relay_cmd": payload["relay"],
        "buzzer": payload["buzzer"],
        "buzzer_cmd": payload["buzzer"],
        "buzzer_alarm": payload.get("buzzer_alarm", payload["buzzer"]),
        "alarm": payload["alarm"],
        "mode": payload["mode"],
        "esp32_ip": payload.get("esp32_ip", ""),
    }


def publish_data(payload):
    global msg_id
    data = {
        "datatype": 1,
        "datas": nle_payload(payload),
        "msgid": msg_id,
    }
    msg_id += 1
    if msg_id > 999999:
        msg_id = 1
    payload_str = json.dumps(data)
    mqtt_client.publish(MQTT_TOPIC_PUB, payload_str)
    log("OK", "MQTT publish:", payload_str)


def main_loop():
    while True:
        try:
            if not ensure_wifi():
                log("WARN", "offline, local data printed only")
                time.sleep(SAMPLE_INTERVAL)
                continue

            # WiFi 连接成功后启动本地 HTTP 命令服务
            global http_server_started, mqtt_client, cmd_mqtt_client
            if not http_server_started and _thread:
                try:
                    _thread.start_new_thread(http_cmd_server, ())
                    http_server_started = True
                    log("OK", "HTTP cmd server thread started")
                except Exception as e:
                    log("ERROR", "HTTP thread start failed:", e)

            # App 直连 MQTT 命令通道（公共 Broker）
            try:
                ensure_cmd_mqtt()
                if cmd_mqtt_client:
                    cmd_mqtt_client.check_msg()
            except OSError as e:
                # Some MicroPython ports report EAGAIN as OSError(-1) when
                # non-blocking check_msg() has no packet available.
                if not e.args or e.args[0] != -1:
                    log("WARN", "CMD MQTT check failed:", e)
                    cmd_mqtt_client = None
            except Exception as e:
                log("WARN", "CMD MQTT check failed:", e)
                cmd_mqtt_client = None

            # Cloud MQTT failures must not block local/MQTT actuator commands.
            try:
                ensure_mqtt()
                if mqtt_client:
                    mqtt_client.check_msg()
            except OSError as e:
                if not e.args or e.args[0] != -1:
                    log("WARN", "cloud MQTT unavailable:", e)
                    mqtt_client = None
            except Exception as e:
                log("WARN", "cloud MQTT unavailable:", e)
                mqtt_client = None

            # Process commands before building/uploading payload, so the App
            # does not receive a stale mode=1 packet after switching to manual.
            payload = build_payload()
            if auto_mode:
                temp_alarm = is_temp_alarm(payload["temperature"])
                auto_control(payload)
                payload["led"] = get_led_state()
                payload["relay"] = get_relay_state()
                payload["buzzer"] = get_buzzer_state()
                payload["buzzer_alarm"] = payload["buzzer"]
                payload["alarm"] = 1 if temp_alarm else 0
                payload["mode"] = MODE_AUTO
            else:
                temp_alarm = is_temp_alarm(payload["temperature"])
                if temp_alarm and not alarm_mute:
                    set_buzzer(True)
                else:
                    set_buzzer(False)
                payload["buzzer"] = get_buzzer_state()
                payload["buzzer_alarm"] = payload["buzzer"]
                payload["alarm"] = 1 if temp_alarm else 0
                payload["mode"] = MODE_MANUAL

            log(
                "DATA",
                "temp={}C humi={}% light={} smoke={}ppm raw={} voltage={}V led={} relay={} buzzer={} alarm={} mode={}".format(
                    payload["temperature"],
                    payload["humidity"],
                    payload["light_value"],
                    payload["smoke_value"],
                    payload["_mq2_raw"],
                    payload["_mq2_voltage"],
                    payload["led"],
                    payload["relay"],
                    payload["buzzer"],
                    payload["alarm"],
                    payload["mode"],
                ),
            )

            if mqtt_client:
                try:
                    publish_data(payload)
                except Exception as e:
                    log("WARN", "MQTT publish skipped:", e)
                    mqtt_client = None
            time.sleep(SAMPLE_INTERVAL)

        except Exception as e:
            log("ERROR", "main loop:", e)
            time.sleep(3)


def startup():
    log("INFO", "ESP32-S3 smart env monitor start")
    log("INFO", "WiFi:", WIFI_SSID)
    log("INFO", "MQTT client:", MQTT_CLIENT_ID)
    init_outputs()
    main_loop()


startup()
