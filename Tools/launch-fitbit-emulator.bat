@echo off
REM ============================================================
REM  Launch fitbit_r1 emulator with Bluetooth bridged to the
REM  real Intel adapter via the Bumble HCI bridge.
REM
REM  What this does:
REM    1. Attaches the Intel BT adapter to WSL (usbipd, busid 8087)
REM    2. Starts bumble-hci-bridge in WSL (root) on :8877
REM    3. Starts an IPv4->IPv6 TCP forwarder if needed
REM       (bridge binds [::1]:8877; emulator dials 127.0.0.1)
REM    4. Launches the emulator with -packet-streamer-endpoint
REM ============================================================
setlocal
set "EMU=%LOCALAPPDATA%\Android\Sdk\emulator\emulator.exe"
set "AVD=fitbit_r1"
set "BRIDGE_SPEC=android-netsim:_:8877,mode=controller usb:8087:0aa7"

REM --- 1. Check if bridge is already listening ---
netstat -ano | findstr ":8877" | findstr "LISTENING" >nul
if not errorlevel 1 goto bridge_ok

echo [*] Port 8877 not listening - starting BLE bridge...

REM --- 2. Attach adapter to WSL (tolerate "already attached") ---
usbipd attach --wsl --busid 8087 >nul 2>&1

REM --- 3. Start bumble bridge detached in WSL ---
start "bumble-hci-bridge" /min wsl -u root -- bumble-hci-bridge %BRIDGE_SPEC%

REM give the bridge a moment to come up
timeout /t 3 /nobreak >nul

REM --- 4. IPv4 forwarder for [::1]:8877 (bridge may only bind IPv6) ---
netstat -ano | findstr "127.0.0.1:8877" | findstr "LISTENING" >nul
if errorlevel 1 (
    echo [*] Starting IPv4 forwarder 127.0.0.1:8877 -^> ::1:8877
    start "bt-forwarder" /min python "%~dp0bt-8877-forwarder.py"
    timeout /t 1 /nobreak >nul
)

:bridge_ok
netstat -ano | findstr ":8877" | findstr "LISTENING" >nul
if errorlevel 1 (
    echo [WARN] Still nothing on 8877 - check WSL/bridge manually.
    echo        Manual: wsl -u root -- bumble-hci-bridge %BRIDGE_SPEC%
    echo.
) else (
    echo [OK] BLE bridge listening on 8877
)

REM --- 5. Launch emulator ---
echo [*] Launching %AVD% ...
start "" "%EMU%" -avd %AVD% -no-snapshot-save -packet-streamer-endpoint localhost:8877
endlocal
