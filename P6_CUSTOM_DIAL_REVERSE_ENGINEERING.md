# FitCloudPro P6 — Custom Watch Face ("Dial") Reverse-Engineering Findings

Date: 2025-11-04
Scope: Can custom watch faces/apps be made for the P6? Answer: **yes for watch faces, via the SDK's own `DialWriter` — no for arbitrary apps.**

## 1. Correction to earlier conclusion

Earlier assessment said "no toolchain exists." **That was wrong.** The SDK ships a complete dial-package writer:

- `com.topstep.fitcloud.sdk.v2.utils.dial.DialWriter` — public class, produces a `.bin` dial package
- `com.topstep.fitcloud.sdk.v2.utils.dial.GUIWriter` — writes the GUI watch-face section; inner structs `WatchFaceOffset_t`, `WatchFaceControl_t`, `Module_t` parse/emit the on-device UI descriptor
- `com.topstep.fitcloud.sdk.v2.utils.dial.DialDrawer` — image compositing helpers (`createDialBackground`, `createDialPreview`, `STYLE_BASE_ON_WIDTH`)

Decompiled from `FitCloudPro-SDK-Android/libs/sdk-fitcloud-v3.0.2.7.aar` (`/tmp/fcsdk/fitcloud-classes`).

## 2. How the official/sample flow works

`sample/.../DialCustomDfuDialogFragment.kt` (lines ~267–297):

1. Download a **base dial .bin** template from FitCloudPro server (`style.binUrl`, API `POST http://fitcloud.hetangsmart.com/public/dial/custom|customgui|get|list`)
2. `DialDrawer.createDialBackground(userBitmap, deviceShape, CENTER_CROP)` — fit user image to screen shape
3. `DialDrawer.createDialPreview(bg, styleBitmap, shape, scale, position, styleBaseOnWidth, w, h)` — composite preview layer
4. `new DialWriter(baseBin, background, preview, position, isSupportGUI)`
   - `setCopyFile(temp)`, `setAutoScaleBackground(true)`, `setAutoScalePreview(true)`
   - `execute()` → writes a new valid `.bin`
5. Push to watch: `FcDfuManager.start(DfuType.DIAL, uri, binFlag)`

`DialWriter` bytecode logs show it patches `"Background"` and `"Preview"` bitmap regions inside the template (`modifyBitmap[%s] bmpOffset`, `bmpNum`, CRC16 fixup via `check_crc16`/`check_crc16_568x`). `modifyStylePosition` supports `Position.TOP/LEFT/RIGHT/BOTTOM`.

## 3. .bin container format (verified on real files)

Sample files: `research/fitcloud-apk/decompiled/apktool/assets/gui_dial*.bin` (bundled inside the official FitCloudPro APK; also copied into BlueBit assets).

### Outer container — `TOPSTEP` magic at offset 0

```
0x00  "TOPSTEP" + 0x01            magic + version
0x08  u32  = 0
0x0C  u32  = total file size (LE)         gui_dial.bin: 0x114390 = 1,131,408 ✓
0x10  u32  = CRC/flags (differs per file)  fe300001 / e73e0001 / 94c40001
0x14  u32  = 0
0x18..0x1F zeros
0x20  item/table region begins
```

At ~0x20–0x68: an item header containing `nameLen=0x34` and the embedded filename:
`gui_dial_binfile_watch_1024000_1_20241011_ota.bin` — i.e. the package wraps an inner `ota.bin` payload.

### `TBUI` section at 0x400

Second magic `TBUI` + version `01 00 00 00`. Contains the GUI watch-face descriptor:

- header fields incl. sizes/counts
- repeating ~0x20-byte **module records** starting ~0x4c0, matching `GUIWriter.Module_t {a:short, b:short, x,y,width,height:int}` — these are the on-screen components (matches `FcDialComponent` position/size/style semantics seen via `requestDialPushInfo`)

### Payload

38 embedded **JPEG** images (`FF D8 FF` magics throughout) — the watch-face bitmaps the writer patches. `header.bin` (1536 B, no magic) is a separate small descriptor table; `header_tp.bin` is a `TOPSTEP`-wrapped "GPS" item.

## 4. What "custom" means — capabilities and limits

| Capability | Status |
|---|---|
| Custom background image on a template watch face | **Supported** — `DialWriter` public API |
| Custom style/preview layer image + position (TOP/LEFT/RIGHT/BOTTOM) | **Supported** |
| Push result to P6 via `DfuType.DIAL` | **Supported** |
| Redesign component layout / hands / complications | **Not supported** — module table comes from the template .bin |
| Arbitrary executable apps / games | **Not supported** — GAME/Sport/UI/GPS packages are vendor binaries; no writer exists for them |
| Firmware (`DfuType.FIRMWARE`) | Vendor packages only |

## 5. Requirements to build a custom dial in BlueBit

1. A compatible **base .bin template** for the target device — options:
   - Bundled APK assets `gui_dial*.bin` (already in BlueBit assets — but must match device `lcd`/`toolVersion`; the three bundled variants cover different screen shapes)
   - Or fetch via `public/dial/custom*` APIs (needs correct `hardwareInfo` hex string = `FcDeviceInfo.toString()` → `getHexStr`, device-reported; brute force of lcd 0–40 × toolVersion 1/1.0/1.0.0/v1/2/3 returned empty — real values must come from `requestDialPushInfo()` on a connected P6)
2. `FcShape` for the device (from `requestDialPushInfo().shape`)
3. User background bitmap → `DialDrawer.createDialBackground` → `DialWriter.execute()` → `FcDfuManager.start(DfuType.DIAL, …)`

## 6. Deep decode — GUI watch-face format (VERIFIED against gui_dial.bin)

Full struct layouts recovered from `GUIWriter` inner classes (toString methods expose real field names) and validated by parsing the real package.

### Container hierarchy

```
TOPSTEP file (outer)
  └─ TBUI file at 0x400: magic "TBUI" + ver(4)=1 + addr?(4) + payloadSize(4)
       payloadSize = fileSize - 0x404  (gui_dial: 0x113f8c ✓)
```

All offsets inside TBUI are relative to the TBUI file start (abs = 0x400 + off).

### WatchFaceOffset_t — 76-byte directory (at TBUI+0x40)

| off | size | field |
|---|---|---|
| 0 | u32 | control_offset (=0xa0) |
| 4 | u16 | control_number (=21) |
| 6 | u16 | control_size (=32) |
| 8 | u32 | bitmap_index_offset (=0xd20) |
| 12 | u16 | bitmap_index_number (=182) |
| 14 | u16 | bitmap_index_size (=12) |
| 16 | u32 | bm_font_index_offset (=0x1920) |
| 20 | u16 | bm_font_index_number (=10) |
| 22 | u16 | bm_font_ascii_number (=96) |
| 24 | u16 | bm_font_index_size (=4) |
| 26 | u16 | reserved |
| 28 | u32 | bitmap_data_offset (=0x4920) |
| 32 | u16 | preview_id (=181) |
| 34 | u8 | is_have_module (=1) |
| 35 | u8 | module_number (=1) |
| 36 | 4×10B | Module_t[4] |

### Module_t — 10 bytes: `{enable:u8, style_number:u8, x:u16, y:u16, width:u16, height:u16}`

### WatchFaceControl_t — 32 bytes × control_number, at control_offset

`{index:u8, control:u8, enable:u8, type:u8, x:u16, y:u16, union_x0_width_x_add:u16, union_y0_height_y_add:u16, Imageid:u32, align:u8, union_time_style_number_language:u8, number:u8, module:u8, style:u8, reserved:u8, styleId:u16[6]}`

### Decoded control semantics (gui_dial.bin, 21 controls)

- idx0 ctl=0 img=180 — full-screen background
- idx1 ctl=9 type=1 @ (62,346,286×150) styleIds=[175..179] — **the user-customizable style module** (5 style bitmaps)
- idx2–16 — 5 styles × 3 controls each: `ctl=2`(static), `ctl=4`(static), `ctl=2 type=1`(animated) with per-style image IDs and mod=1, sty=0..4 — **watch hands** (hour/minute/second per style)
- idx17–19 ctl=255 en=0 — unused module slots (match disabled Module_t entries)
- idx20 ctl=6 img=181=preview_id — preview thumbnail

### Bitmap index — 12-byte entries ×182

`{id:u16, ?:u16(=0x020e), width:u16(=26), height:u16(=44), offset:u32}` — maps Imageid → JPEG location/size (hand bitmaps ~26×44px).

### bm_font — bitmap font for rendered text (digits), 10 glyphs ×4B index, ascii_number=96.

### CRC

`DialWriter.check_crc16` reads last 512B, masks bytes 372–404, computes custom CRC (`a(seed,buf,off,len)`) over two regions — implementable or just reuse `DialWriter.execute()` which handles it.

## 7. Authoring feasibility — updated verdict

**Layout authoring is now technically possible**: every structure is decoded and validated. A custom watch face = build TBUI (offset table + control table + module table + bitmap index + bm_font + JPEG payload), wrap in TOPSTEP container, CRC16. Open unknowns: control-id enum semantics (which ctl# = hour vs minute vs complication — inferable by diffing the 3 bundled .bins and correlating `ctl`/`type`/`mod`/`sty` fields), exact offset-base conventions, and CRC polynomial (in `DialWriter.a(int,byte[],int,int)`).

Safe path remains: `DialWriter` reskinning of vendor templates (public API). Novel layouts = build TBUI by hand (now documented) or patch module/control fields in a template bin + CRC fixup — testable on-device since dial DFU is a normal user feature.

## 8. Remaining unknowns — RESOLVED

### 8a. Control-ID semantics (VERIFIED via 3-file diff + GUIWriter bytecode)

`GUIWriter.a()` bytecode explicitly maps: `control==0 && module==0` → **"background"**, `control==6 && type==1` → **"preview"**, `control==9 && module_number==1` → **style module** (position TOP→module[1], BOTTOM→module[0], LEFT/RIGHT similarly). Observed IDs:

| ctl | meaning |
|---|---|
| 0 | background image (full screen) |
| 2 | animated element, type=0 static frame / type=1 animated (watch hands — 3 per style) |
| 4 | second animated element type (other hand) |
| 6 | preview thumbnail (type=1) |
| 9 | user-customizable style module (5 styleIds) |
| 255 | unused/disabled slot |

Diff of all 3 .bins: gui_dial & 368_448 share identical control layout (only coords/img IDs differ per screen); titan permutes record order — **`index` field is authoritative, record order is not**. Per-style hand images: `ctl2ty0 img=1+2s`, `ctl2ty1 img=2+2s`, `ctl4 img=0x69+14s`.

`img` u32 high byte = style count for multi-style controls (0x05=5 styles, 0x07 sentinel on disabled).

### 8b. CRC16 (RESOLVED)

Table-driven CRC-16: `crc = (crc >> 8) ^ CRC16_TABLE[(crc ^ byte) & 0xFF]`, table = `com.topstep.wearkit.base.utils.CRCUtilKt.CRC16_TABLE` (256 ints, extractable from sdk-base AAR — values match CRC-16/ARC family). `check_crc16` reads last 512B, masks bytes 372–404, seeds 0 and 1008 over two regions. **Or just call `DialWriter.execute()` — it handles CRC internally.**

### 8c. Offset bases + bitmap format (RESOLVED — biggest finding)

- **All TBUI-internal offsets are relative to the TBUI section start** (abs = TBUI_pos + off): controls @0x400+0xa0=0x4a0 ✓, bitmap index @0x400+0xd20=0x1120 ✓, bitmap data @0x400+0x4920=0x4d20 ✓ (confirmed in GUIWriter seek math: `bitmap_index_offset + Imageid*12 + 2 + base`)
- **Bitmap index entry = 12B**: `{id:u16, f1:u8(=0x0e), f2:u8(=0x02), width:u16, height:u16, dataOffset:u32}` — dataOffset relative to TBUI start
- **Bitmap payload = "PA" palette format, NOT JPEG**: `50 41` magic + w/h + palette of RGB565 colors + indexed pixels. 180 PA records found matching index entries. The JPEGs in the file belong to a different section (background/preview).
- **`PaletteParser`/`PaletteData`/`ImageData` are public SDK classes** — `paletteDataFromBitmap(Bitmap)` ENCODES PA format, `parse()` DECODES it (ImageData has frameDelay/frameCount → **animated frames supported**). Full codec is in the SDK.

## 9. End-to-end verification test (PASSED)

Ran the vendor's own parser (`GUIWriter.WatchFaceOffset_t/WatchFaceControl_t.createFromFile`) via plain `javac`/`java` on `gui_dial.bin` — **all 21 controls + offset table decoded flawlessly**, confirming every field name and offset:

- `control=0`→background (Imageid=180), `control=9`→style module (union_time_style_number_language=5 → 5 styles, styleId=[175..179]), `control=6`→preview (Imageid=181), `control=2/4`→per-style hands (mod=1, sty=0..4), `control=255`→disabled module slots
- **Correction to manual parse**: `union_time_style_number_language` u8 field sits between `align` and `number` — my earlier byte-level read had mislabeled img/flags; vendor parse is authoritative

Bitmap index cross-check (12B entries at TBUI+0xd20):

| id | format | dims | payload |
|---|---|---|---|
| 0–5 | PA (f2=0x02) | 26×44 | watch-hand palette bitmaps |
| 175–179 | PA | **286×150** | style-module images — dims exactly match control's union_w/h ✓ |
| 180 | BMP (f2=0x05) | 410×502 | background (`BM` magic verified) |
| 181 | BMP | 274×335 | preview |

`f2` byte = payload format selector (0x02=PA palette, 0x05=BMP-family); `f1`=0x0e constant.

**Every layer of the format is now verified**: TOPSTEP container → TBUI section → offset table → control/module tables → bitmap index → PA/BMP payloads. The only remaining piece is CRC16 exactness, handled internally by `DialWriter`.

## 10. Final verdict

**Custom watch-face authoring is fully feasible with public SDK APIs alone**:

- Reskin: `DialWriter` (template + bitmaps)
- Author layouts: build/patch TBUI tables (all fields decoded) + `PaletteParser.paletteDataFromBitmap` for assets + CRC via `DialWriter` — or patch a template .bin's control/module tables and re-CRC
- Animated watch hands supported (frameDelay/frameCount in ImageData)

True custom *apps* remain impossible — no app runtime exists on the P6; GAME/Sport/UI/GPS packages are vendor binaries with no public writer.

Next step if pursued: wire a "custom watch face" flow into BlueBit — pick template .bin (bundled or server), let user choose photo, `DialWriter` → DFU push, all behind the existing LOGIN-only connector.

## 11. Live P6 push test (VERIFIED on hardware — 2026-11-11)

Tested end-to-end on a real P6 through BlueBit's FitCloud connector (`FcDfuManager.start(DfuType.DIAL, uri, binFlag=0)`).

### Two dial container formats exist — device picks one

| Format | Magic | DFU mode | Devices |
|---|---|---|---|
| `TOPSTEP` container | `54 4F 50 53 54 45 50` | `MODE_TP_OTA` (feature 534 PLATFORM_OTA) | TP_OTA-capable devices |
| Realtek OTA image | `01 00 02 02 09 02 00 04` | `MODE_8762C` (Realtek `com.realsil.sdk.dfu`) | This P6 (`PLATFORM_OTA=false`, `IPV=I09P0012V01`) |

The bundled SDK assets `gui_dial*.bin`/`header_tp.bin` are **TOPSTEP/TP_OTA format** — pushing one to this P6 fails: Realtek loader logs `not a pack file(0x4F54)`, `miss required type 0x0001`, misparses the magic as an image header (`imageId=0x4554`), then `wait writeDescriptor` times out → `DFU push failed: null`.

### Server dial packages are per-format

`POST http://fitcloud.hetangsmart.com/public/dial/customgui` with `lcd=21&toolVersion=1.0.0.0&platform=gui` returns GUI dial templates whose `binUrl` downloads **Realtek OTA format** `.bin` files (e.g. dialNum=114000 → 528,260 bytes, `01 00 02 02` magic, `TBUI` section at file offset **0x600** — vs 0x400 inside TOPSTEP). The official FitCloudPro app pushes these same bins with `binFlag:0`.

### Successful custom push

Patched `official_dial.bin` (a dial the official app had just pushed successfully): `WatchFaceControl_t` record #4 (hour hand, `control=2 type=2 Imageid=1`) x-coordinate 30 → 90. Pushed via BlueBit diagnostic — DFU progress 0→100%, state 524, ~35 s, watch rendered the displaced hand. **Custom dial content is device-accepted.**

### Realtek-format TBUI layout (verified)

- OTA header: 1536-byte `header.bin`-style preamble (starts `01 00 02 02`); `TBUI` magic at **0x600**
- `WatchFaceOffset_t` at TBUI+0x40 — same 76-byte structure; e.g. official dial: 10 controls, bitmap_index_offset=3360, 71 entries, bitmap_data_offset=18720, preview_id=70
- Control records identical 32-byte `WatchFaceControl_t` layout; x/y are u16 LE at record offsets +4/+6
- **Bitmap payload format differs from TOPSTEP dials**: index `f2=0x03` (vs 0x02=PA / 0x05=BMP); no `PA`/`BM`/JPEG magic found — pixel encoding still unmapped (see §12)

### Recovery

Stock dial = `official_dial.bin` (unmodified copy saved); re-push via same diagnostic or official app.
