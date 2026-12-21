import frida, time, os
PKG = "com.fitbit.FitbitMobile"
SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "r3_api_hook.js")
OUT = "/tmp/r3_api_capture.log"
device = frida.get_usb_device()
pid = int(os.environ.get("FRIDA_PID", "0"))
session = device.attach(pid if pid else PKG)
script = session.create_script(open(SCRIPT, encoding="utf-8").read())
def on_message(msg, data):
    line = msg.get("payload", "") if msg.get("type") == "send" else "[frida-error] " + str(msg)
    print(line, flush=True)
    with open(OUT, "a", encoding="utf-8") as f:
        f.write(line + "\n")
script.on("message", on_message)
script.load()
print("attached", flush=True)
while True:
    time.sleep(3600)
