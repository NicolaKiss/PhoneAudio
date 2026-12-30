"""PC side: sends Windows sound to the phone, plays the phone mic into VB-CABLE."""
import random, socket, struct, threading, time, tkinter as tk
import numpy as np
import pyaudiowpatch as pyaudio

PORT, RATE, CHUNK = 50505, 48000, 240          # 240 samples = 5 ms, mono 16-bit
PIN = random.randint(100000, 999999)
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
    global phone, last_seen
    while True:
        try:
            data, addr = sock.recvfrom(4096)
        except OSError:          # Windows raises this if the phone app closes
            continue
        if not data.startswith(HEADER):
            continue
        phone, last_seen = addr, time.time()
        if mic_on.is_set():
            with lock:
                buf.extend(data[6:])
                if len(buf) > RATE * 2 * 100 // 1000:    # over 100 ms: drop old audio
                    del buf[:-RATE * 2 * 40 // 1000]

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
            out = resample(x, rate, RATE).astype(np.int16).tobytes()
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
            if len(buf) >= (need if primed else need + RATE * 2 * 25 // 1000):
                raw, primed = bytes(buf[:need]), True
                del buf[:need]
            else:
                raw, primed = bytes(need), False
        x = resample(np.frombuffer(raw, np.int16), RATE, rate)
        x = np.resize(x, frames).astype(np.int16)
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
status = tk.Label(root)
status.pack(pady=10)
speaker = speaker_stream()
mic = mic_stream()
threading.Thread(target=receive, daemon=True).start()

def tick():
    text = "Phone connected" if time.time() - last_seen < 2 else "Waiting for phone"
    status.config(text=text + ("" if speaker else "\nSet your real speakers as Windows default output, then restart") + ("" if mic else "\nVB-CABLE not found: mic disabled"))
    root.after(500, tick)

tick()
root.mainloop()
