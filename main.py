import network
import time
import json
import neopixel
from machine import Pin, ADC

try:
    import dht
except Exception:
    dht = None

from umqtt.simple import MQTTClient


# =========================
# WiFi
# =========================
WIFI_SSID = "HONOR"
WIFI_PASSWORD = "12345678"

# =========================
# NLECloud（只上传数据，不订阅命令）
# =========================
NLE_SERVER = "mqtt.nlecloud.com"
NLE_PORT = 1883
NLE_CLIENT_ID = "sadasdadsad"
NLE_USERNAME = "1436690"
NLE_PASSWORD = "959b6eb62f65449d84805437fb9f9e7e"
NLE_TOPIC_PUB = b"/sys/1436690/sadasdadsad/sensor/datas"

# =========================
# App 命令通道（唯一命令入口）
# =========================
CMD_SERVER = "broker-cn.emqx.io"
CMD_PORT = 1883
CMD_CLIENT_ID = "sadasdadsad_cmd"
CMD_TOPIC = b"smartenv/sadasdadsad/cmd"

# =========================
# Pins
# =========================
DHT_PIN = 4
RELAY_PIN = 5
BUZZER_PIN = 6
LIGHT_PIN = 7
MQ2_AO_PIN = 15
LED_PIN = 48

# =========================
# Logic config
# =========================
TEMP_LIMIT = 30.0
SMOKE_ALARM_PPM = 300
LIGHT_LIMIT = 300
RELAY_ACTIVE_LEVEL = 0
BUZZER_ACTIVE_LEVEL = 1
SAMPLE_INTERVAL = 2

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
nle_client = None       # NLECloud: 只发数据
cmd_client = None       # emqx: 只收命令
auto_mode = True
alarm_mute = False
msg_id = 1
manual_led = 0
manual_relay = 0
cmd_reconnect_tick = 0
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


def init_outputs():
    set_led(False)
    set_relay(False)
    set_buzzer(False)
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
    except Exception:
        pass
    wifi_obj.active(True)
    time.sleep(1)
    if wifi_obj.isconnected():
        log("OK", "WiFi connected:", wifi_obj.ifconfig())
        return True
    try:
        wifi_obj.connect(WIFI_SSID, WIFI_PASSWORD)
    except OSError:
        return False
    for i in range(20, 0, -1):
        if wifi_obj.isconnected():
            log("OK", "WiFi connected:", wifi_obj.ifconfig())
            return True
        time.sleep(1)
    log("ERROR", "WiFi timeout")
    return False


def ensure_wifi():
    if wifi_obj is None or not wifi_obj.isconnected():
        return wifi_connect()
    return True


# ==========================================================
# 命令回调（只有 emqx cmd_client 会触发，NLECloud 不会触发）
# ==========================================================
def cmd_callback(topic, msg):
    global auto_mode, alarm_mute, manual_led, manual_relay
    global TEMP_LIMIT, SMOKE_ALARM_PPM, LIGHT_LIMIT

    log("CMD", "topic:", topic, "msg:", msg)
    try:
        data = json.loads(msg)
    except Exception:
        log("ERROR", "JSON parse failed")
        return

    # 兼容 NLECloud 格式 {"apiTag":"led","data":1}
    tag = data.get("apitag", data.get("apiTag", None))
    val = data.get("data", data.get("value", None))
    if tag is not None and val is not None:
        data = {tag: val}

    if "mode" in data:
        v = data["mode"]
        auto_mode = (v == "auto" or v == 1 or v == "1")
        log("CMD", "mode ->", "auto" if auto_mode else "manual")

    if "temp_limit" in data:
        TEMP_LIMIT = float(data["temp_limit"])
    if "smoke_limit" in data:
        SMOKE_ALARM_PPM = int(float(data["smoke_limit"]))
    if "light_limit" in data:
        LIGHT_LIMIT = int(float(data["light_limit"]))

    if "buzzer_mute" in data:
        alarm_mute = int(data["buzzer_mute"]) == 1
        if alarm_mute:
            set_buzzer(False)
        log("CMD", "buzzer_mute ->", alarm_mute)

    # 兼容 led_cmd / relay_cmd / buzzer_cmd
    if "led_cmd" in data:
        data["led"] = data["led_cmd"]
    if "relay_cmd" in data:
        data["relay"] = data["relay_cmd"]
    if "buzzer_cmd" in data:
        data["buzzer"] = data["buzzer_cmd"]

    has_executor = "led" in data or "relay" in data or "buzzer" in data
    if has_executor:
        auto_mode = False

    if "led" in data:
        manual_led = int(data["led"])
        set_led(manual_led == 1)
        log("CMD", "led ->", manual_led)
    if "relay" in data:
        manual_relay = int(data["relay"])
        set_relay(manual_relay == 1)
        log("CMD", "relay ->", manual_relay)
    if "buzzer" in data:
        bv = int(data["buzzer"])
        set_buzzer(bv == 1)
        log("CMD", "buzzer ->", bv)


# ==========================================================
# NLECloud MQTT（只连接+发布，不订阅任何 topic）
# ==========================================================
def nle_connect():
    global nle_client
    try:
        nle_client = MQTTClient(
            client_id=NLE_CLIENT_ID,
            server=NLE_SERVER,
            port=NLE_PORT,
            user=NLE_USERNAME,
            password=NLE_PASSWORD,
            keepalive=60,
        )
        nle_client.connect()
        log("OK", "NLECloud connected (pub only)")
    except Exception as e:
        log("WARN", "NLE connect failed:", e)
        nle_client = None


def ensure_nle():
    global nle_client
    if nle_client is None:
        nle_connect()
        return
    try:
        nle_client.ping()
    except Exception:
        nle_client = None
        nle_connect()


# ==========================================================
# emqx 命令 MQTT（唯一命令入口，定期强制重连）
# ==========================================================
def cmd_connect():
    global cmd_client
    try:
        if cmd_client:
            try:
                cmd_client.disconnect()
            except Exception:
                pass
        cmd_client = MQTTClient(
            client_id=CMD_CLIENT_ID,
            server=CMD_SERVER,
            port=CMD_PORT,
            keepalive=60,
        )
        cmd_client.set_callback(cmd_callback)
        cmd_client.connect()
        cmd_client.subscribe(CMD_TOPIC)
        log("OK", "CMD connected:", CMD_SERVER, "sub:", CMD_TOPIC)
    except Exception as e:
        log("ERROR", "CMD connect failed:", e)
        cmd_client = None


def ensure_cmd():
    global cmd_client, cmd_reconnect_tick
    cmd_reconnect_tick += 1
    if cmd_client is None:
        cmd_connect()
        cmd_reconnect_tick = 0
        return
    # 每25次（约5秒）ping一次保活，每150次（约30秒）强制重连
    if cmd_reconnect_tick >= 150:
        cmd_reconnect_tick = 0
        cmd_connect()
    elif cmd_reconnect_tick % 25 == 0:
        try:
            cmd_client.ping()
        except Exception:
            cmd_client = None
            cmd_connect()


# ==========================================================
# 传感器读取
# ==========================================================
def read_dht11():
    global last_temp, last_humi
    if not dht_sensor:
        return last_temp, last_humi
    try:
        dht_sensor.measure()
        last_temp = float(dht_sensor.temperature())
        last_humi = int(dht_sensor.humidity())
    except Exception:
        pass
    return last_temp, last_humi


def read_light():
    raw = 0
    for _ in range(8):
        raw += light_adc.read()
        time.sleep_ms(5)
    raw //= 8
    lux = int(raw * 1000 / 4095)
    return (1 if lux >= LIGHT_LIMIT else 0), lux


def read_smoke():
    total = 0
    for _ in range(12):
        total += mq2_adc.read()
        time.sleep_ms(8)
    raw = total // 12
    voltage = raw * 3.3 / 4095
    if voltage <= 0.10:
        ppm = 80
    elif voltage <= 0.30:
        ppm = 80 + (voltage - 0.10) * 200
    else:
        ppm = 120 + (voltage - 0.30) * 480
    ppm = max(0, min(9999, int(ppm)))
    return (1 if ppm >= SMOKE_ALARM_PPM else 0), ppm, raw, round(voltage, 3)


# ==========================================================
# 主循环
# ==========================================================
def main_loop():
    global msg_id, nle_client, cmd_client

    loop_count = 0

    while True:
        try:
            if not ensure_wifi():
                time.sleep(1)
                continue

            # --- 每200ms：检查 App 命令（排空消息队列）---
            ensure_cmd()
            if cmd_client:
                for _ in range(5):
                    try:
                        cmd_client.check_msg()
                    except Exception:
                        break

            # 手动模式下维持执行器状态
            if not auto_mode:
                set_led(manual_led == 1)
                set_relay(manual_relay == 1)

            loop_count += 1
            # --- 每10次（约2秒）：读传感器 + 控制 + 上传 ---
            if loop_count < 10:
                time.sleep_ms(200)
                continue
            loop_count = 0

            # 读传感器
            temp, humi = read_dht11()
            light_state, light_val = read_light()
            smoke_state, smoke_val, mq2_raw, mq2_v = read_smoke()

            # 自动模式下控制执行器
            if auto_mode:
                temp_alarm = temp > TEMP_LIMIT
                set_led(temp_alarm)
                set_relay(light_state == 0)
                set_buzzer(temp_alarm and not alarm_mute)
            else:
                if temp > TEMP_LIMIT and not alarm_mute:
                    set_buzzer(True)
                else:
                    set_buzzer(False)

            # 构造上报数据
            payload = {
                "temperature": temp, "humidity": humi,
                "light_value": light_val, "light": light_state,
                "smoke_value": smoke_val, "smoke": smoke_state,
                "led": get_led_state(), "led_cmd": get_led_state(),
                "relay": get_relay_state(), "relay_cmd": get_relay_state(),
                "buzzer": get_buzzer_state(), "buzzer_cmd": get_buzzer_state(),
                "alarm": 1 if smoke_state else 0,
                "mode": 1 if auto_mode else 0,
                "esp32_ip": wifi_obj.ifconfig()[0] if wifi_obj else "",
            }

            log("DATA", "t={}C h={}% l={} s={}ppm led={} relay={} buz={} mode={}".format(
                temp, humi, light_val, smoke_val,
                get_led_state(), get_relay_state(), get_buzzer_state(),
                1 if auto_mode else 0))

            # 上传 NLECloud（只发不收）
            try:
                ensure_nle()
                if nle_client:
                    pub = json.dumps({"datatype": 1, "datas": payload, "msgid": msg_id})
                    nle_client.publish(NLE_TOPIC_PUB, pub)
                    msg_id = msg_id + 1 if msg_id < 999999 else 1
            except Exception as e:
                log("WARN", "NLE pub failed:", e)
                nle_client = None

        except Exception as e:
            log("ERROR", "loop:", e)
            time.sleep(3)


def startup():
    log("INFO", "ESP32-S3 SmartEnv start")
    init_outputs()
    main_loop()


startup()
