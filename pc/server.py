"""PC side: sends Windows sound to the phone, plays the phone mic into VB-CABLE."""
import json, os, random, socket, struct, threading, time, tkinter as tk
import numpy as np
import pyaudiowpatch as pyaudio

PORT, RATE, CHUNK = 50505, 48000, 240          # 240 samples = 5 ms, mono 16-bit
CFG = os.path.join(os.path.dirname(os.path.abspath(__file__)), "settings.json")
DEFAULTS = {"buffer": 30, "limit": 120, "speaker": 100, "mic": 100}
cfg = dict(DEFAULTS, pin=random.randint(100000, 999999))
try:
    with open(CFG) as f:
        cfg.update(json.load(f))
except (OSError, ValueError):
    pass
PIN = cfg["pin"]
packets, drops = 0, 0
levels = {"mic": 0, "speaker": 0}

def save():
    with open(CFG, "w") as f:
        json.dump(cfg, f)

def gain(x, percent):
    return np.clip(x * (percent / 100), -32768, 32767).astype(np.int16)

HEADER = b"PA" + struct.pack(">I", PIN)

sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
sock.bind(("0.0.0.0", PORT))
phone, last_seen = None, 0.0
buf, lock, primed = bytearray(), threading.Lock(), False

def resample(x, src, dst):
    if src == dst:
        return x
    n = int(round(len(x) * dst / src))
    return np.interp(np.arange(n) * src / dst, np.arange(len(x)), x)

def receive():
    global phone, last_seen, packets, drops
    while True:
        try:
            data, addr = sock.recvfrom(4096)
        except OSError:          # Windows raises this if the phone app closes
            continue
        if data == b"PAFIND":    # phone is searching for this PC
            sock.sendto(b"PAHERE", addr)
            continue
        if not data.startswith(HEADER):
            continue
        phone, last_seen = addr, time.time()
        packets += 1
        if mic_on.is_set():
            with lock:
                buf.extend(data[6:])
                if len(buf) > RATE * 2 * max(cfg["limit"], cfg["buffer"] + 20) // 1000:
                    del buf[:-RATE * 2 * cfg["buffer"] // 1000]
                    drops += 1

pa = pyaudio.PyAudio()
wasapi = pa.get_host_api_info_by_type(pyaudio.paWASAPI)

def speaker_stream():
    dev = pa.get_default_wasapi_loopback()
    if "CABLE" in dev["name"] or "VB-Audio" in dev["name"]:
        return None              # capturing the cable would loop the mic back to the phone
    rate, ch = int(dev["defaultSampleRate"]), dev["maxInputChannels"]
    def cb(data, frames, t, status):
        if phone and spk_on.is_set() and time.time() - last_seen < 2:
            x = np.frombuffer(data, np.int16).reshape(-1, ch)[:, :2].mean(axis=1)
            y = gain(resample(x, rate, RATE), cfg["speaker"])
            levels["speaker"] = max(levels["speaker"], int(np.abs(y.astype(np.int32)).max(initial=0)))
            out = y.tobytes()
            for i in range(0, len(out), CHUNK * 2):
                sock.sendto(out[i:i + CHUNK * 2], phone)
        return (None, pyaudio.paContinue)
    return pa.open(format=pyaudio.paInt16, channels=ch, rate=rate, input=True,
                   input_device_index=dev["index"], frames_per_buffer=rate // 200,
                   stream_callback=cb)

def mic_stream():
    for i in range(pa.get_device_count()):
        d = pa.get_device_info_by_index(i)
        if d["hostApi"] == wasapi["index"] and "CABLE Input" in d["name"] and d["maxOutputChannels"]:
            break
    else:
        return None
    rate, ch = int(d["defaultSampleRate"]), d["maxOutputChannels"]
    def cb(_, frames, t, status):
        global primed
        need = int(round(frames * RATE / rate)) * 2
        with lock:
            if len(buf) >= (need if primed else need + RATE * 2 * cfg["buffer"] // 1000):
                raw, primed = bytes(buf[:need]), True
                del buf[:need]
            else:
                raw, primed = bytes(need), False
        x = resample(np.frombuffer(raw, np.int16), RATE, rate)
        x = gain(np.resize(x, frames), cfg["mic"])
        levels["mic"] = max(levels["mic"], int(np.abs(x.astype(np.int32)).max(initial=0)))
        return (np.repeat(x, ch).tobytes(), pyaudio.paContinue)
    return pa.open(format=pyaudio.paInt16, channels=ch, rate=rate, output=True,
                   output_device_index=d["index"], frames_per_buffer=rate // 100,
                   stream_callback=cb)

def local_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))
        return s.getsockname()[0]
    except OSError:
        return "run ipconfig to find it"
    finally:
        s.close()

root = tk.Tk()
root.title("PhoneAudio")
spk_on, mic_on = threading.Event(), threading.Event()
spk_on.set(); mic_on.set()
tk.Label(root, text=f"IP: {local_ip()}\nPIN: {PIN}", font=("Segoe UI", 18)).pack(padx=30, pady=10)
for name, ev in (("PC sound to phone", spk_on), ("Phone mic to PC", mic_on)):
    v = tk.BooleanVar(value=True)
    tk.Checkbutton(root, text=name, variable=v,
                   command=lambda v=v, e=ev: e.set() if v.get() else e.clear()).pack()
scales = {}
for key, label, lo, hi in (("buffer", "Mic buffer (ms)", 10, 200), ("limit", "Max mic delay (ms)", 40, 500),
                           ("speaker", "Speaker volume (%)", 0, 200), ("mic", "Mic gain (%)", 0, 300)):
    w = tk.Scale(root, from_=lo, to=hi, label=label, orient="horizontal", length=300,
                 command=lambda v, k=key: cfg.__setitem__(k, int(v)))
    w.set(cfg[key])
    w.pack()
    scales[key] = w

def reset():
    for k, w in scales.items():
        w.set(DEFAULTS[k])

def copy_ip():
    root.clipboard_clear()
    root.clipboard_append(local_ip())

for label, action in (("Save settings", save), ("Reset defaults", reset), ("Copy IP", copy_ip)):
    tk.Button(root, text=label, width=20, command=action).pack(pady=2)
tk.Button(root, text="Quit PhoneAudio", width=20, command=root.destroy).pack(pady=2)
meters = {}
for key, label in (("mic", "Mic level"), ("speaker", "Speaker level")):
    tk.Label(root, text=label).pack()
    c = tk.Canvas(root, width=300, height=12, bg="#222222", highlightthickness=0)
    c.pack()
    meters[key] = (c, c.create_rectangle(0, 0, 0, 12, fill="#33cc66", width=0))

def draw():
    for key, (c, bar) in meters.items():
        c.coords(bar, 0, 0, 300 * min(1, levels[key] / 32768) ** 0.5, 12)
        levels[key] = levels[key] * 7 // 10
    root.after(80, draw)

draw()
status = tk.Label(root)
status.pack(pady=10)
speaker = speaker_stream()
mic = mic_stream()
threading.Thread(target=receive, daemon=True).start()

def tick():
    text = "Phone connected" if time.time() - last_seen < 2 else "Waiting for phone"
    status.config(text=text + f"\nPackets: {packets}   Trims: {drops}" + ("" if speaker else "\nSet your real speakers as Windows default output, then restart") + ("" if mic else "\nVB-CABLE not found: mic disabled"))
    root.after(500, tick)

save()
tick()
root.mainloop()
