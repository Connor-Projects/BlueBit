# BlueBit — Agent Notes

## Build & install (Android)

```bash
cd BlueBitApp
./gradlew :app:assembleDebug
adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk
```

## Emulator BLE setup (FitCloud P6 testing)

The `fitbit_r1` AVD has **no Bluetooth** unless launched with a packet-streamer
endpoint pointing at a Bumble HCI bridge that forwards the host's real adapter.

### One-command launch

`tools/launch-fitbit-emulator.bat` automates the whole chain: usbipd attach →
`wsl -u root bumble-hci-bridge android-netsim:_:8877,mode=controller usb:8087:0aa7`
→ IPv4→IPv6 forwarder (`tools/bt-8877-forwarder.py`, needed because the bridge
binds `[::1]` while the emulator dials `127.0.0.1`) → emulator launch.

Manual equivalent, if the script fails:

```bash
usbipd attach --wsl --busid 8087
wsl -u root -- bumble-hci-bridge android-netsim:_:8877,mode=controller usb:8087:0aa7
python tools/bt-8877-forwarder.py   # only if bridge is IPv6-loopback only
"$LOCALAPPDATA/Android/Sdk/emulator/emulator.exe" \
    -avd fitbit_r1 -no-snapshot-save \
    -packet-streamer-endpoint localhost:8877
```

**Do NOT** use `-packet-streamer-endpoint grpc://localhost:8877` — the URI
crashes the emulator. The format is `host:port`.

Verify: `netstat -ano | grep 8877` should show an ESTABLISHED pair, and
`adb logcat | grep RxBle` should show GATT traffic.

### Driving the emulator UI

- `adb shell uiautomator dump /sdcard/ui.xml && adb shell cat /sdcard/ui.xml`
  gives every element's text + bounds; tap centres with `input tap x y`.
- Home "Connect" button is a no-op (`onConnect = {}`); real connect is
  Devices tab → device row → DeviceDetail → Connect (runs provider.connect,
  i.e. BIND on first bind, LOGIN afterwards).
- Developer Diagnostics (Settings → enable "Diagnostic Mode" →
  "Developer Diagnostics") hosts FitCloud actions with the hardcoded P6
  address `90:EB:99:D6:5F:99` — use this when the device isn't in the scan
  list (a connected watch doesn't advertise, so DeviceDetail is unreachable
  via scan after app restart).

## FitCloud P6 (`90:EB:99:D6:5F:99`) — proven facts

- LCD = 21 → **240×286 rect**. `requestLcdShape()` throws
  `FcUnSupportFeatureException`; `requestDialPushInfo()` crashes in the SDK
  parser (AIOOBE). Use `FcShape.createFromLcd(21)` as fallback.
- DFU mode: `PLATFORM_OTA=false` → Realtek 8762C path (`DfuType.DIAL` works).
- `binFlag=0` is correct for dial pushes (matches official app).
- Auth: factory-reset watch needs one BIND (`provider.connect`,
  `bindOrLogin=true`); afterwards `reconnect`/LOGIN works.
- Official FitCloudPro app must be stopped/disabled while testing — it
  competes for the BLE link and causes `FcAuthException` flapping.

## Watch-face (dial) authoring — WORKING

Pipeline proven end-to-end (custom bg+preview rendered on device):

1. Base bin: Realtek OTA format (`01 00 02 02` header, TBUI section at 0x600).
   Server dial library: `lcd=21&toolVersion=1.0.0.0&platform=gui`.
   Bundled template: `BlueBitApp/app/src/androidMain/assets/gui_dial_test.bin`.
2. Author on-device with SDK classes:
   `DialDrawer.createDialBackground/createDialPreview` →
   `DialWriter(bin, bg, preview, Position.BOTTOM, isSupportGUI=true)`
   (+ `setCopyFile`, `setAutoScale*`) → `execute()` → CRC16 fixed automatically.
   Implementation: `FitCloudDialInspector.pushCustomDial()`.
3. Push: `fcSDK.connector.newDfuManager(true).start(DfuType.DIAL, uri, 0)`.
   ~35 s transfer, ends state 524 / `PROGRESS_IMAGE_ACTIVE_SUCCESS`.

TBUI layout (offsets relative to section base j=1536):
- `j+16` u32 → WatchFaceOffset_t (control table, bitmap index @12B entries,
  bitmap data). Bitmap index entry: `[u8 bpp][u8 cf][u16 w][u16 h][u32 addr]`.
- bpp=8 = palettized; palette count u16 at `dataAddr+(h+1)*4`, rows via
  h×u32 offset table. GUI dial on this device: 10 controls, bg=bitmap 56
  (240×286), preview=bitmap 70 (160×191).

**Open issue:** pushed custom dial transferred + activated but does NOT
appear in the watch's face picker (only stock faces). Likely needs the
correct dial-space/binFlag or an activate step; `requestDialPushInfo()`
crash blocks reading dialSpaces — investigate via native P6 diagnostic or
compare official-app dial push behaviour.

## Boot/shutdown logo — NOT SUPPORTED on this firmware

`LogoWriter` + `DfuType.UI` path is correctly implemented
(`FitCloudDialInspector.pushTestLogo()`) but the watch NAKs
`OPCODE_DFU_START_DFU` (0x0202) for image type 0x27BF — firmware lacks the
logo handler (consistent with LCD_SHAPE/dial-info being unsupported).
Works only on newer firmware.
