import frida, subprocess, time, os, sys

PKG = "com.fitbit.FitbitMobile"
HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, "r1_frida_hooks.js")
OUT = os.path.join(HERE, "r1_capture.log")
SRC = open(SCRIPT, encoding="utf-8").read()

def pidof():
    try:
        out = subprocess.check_output(
            ["adb", "shell", "pidof", PKG], text=True).strip().split()
        return int(out[0]) if out else None
    except Exception:
        return None

def on_message(msg, data):
    line = msg.get("payload", "") if msg.get("type") == "send" else "[frida-error] " + str(msg)
    print(line, flush=True)
    try:
        with open(OUT, "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except Exception:
        pass

device = frida.get_usb_device()
attached_pid = None
session = None
script = None

print("watchdog started", flush=True)
while True:
    pid = pidof()
    if pid and pid != attached_pid:
        try:
            if session:
                session.detach()
        except Exception:
            pass
        try:
            session = device.attach(pid)
            script = session.create_script(SRC)
            script.on("message", on_message)
            script.load()
            attached_pid = pid
            print(f"[watchdog] attached pid={pid}", flush=True)
        except Exception as e:
            print(f"[watchdog] attach failed pid={pid}: {e}", flush=True)
            attached_pid = None
            time.sleep(2)
    time.sleep(2)
