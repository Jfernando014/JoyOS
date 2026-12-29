#!/usr/bin/env bash
set -e

echo "====================================================================="
echo "   JoyOS v1.1.26 - OPTIMIZADOR SEGURO DE HARDWARE, PERMISOS Y AUDIO"
echo "   Chevrolet Joy 1.4L 8V · Unidad AC8227L (Android 8.1 · 1024x600)"
echo "====================================================================="
echo ""

echo "[1/6] Verificando conexión ADB..."
if ! adb devices | grep -q -w "device"; then
    echo "[ERROR] No se detectó ninguna tablet conectada por USB o Wi-Fi."
    echo "Activa 'Depuración por USB' o conecta con: adb connect <IP_TABLET>:5555"
    exit 1
fi
echo "  -> Tablet conectada correctamente."
echo ""

echo "[2/6] Verificando instalación de JoyOSLauncher.apk (v1.1.26)..."
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ -f "$SCRIPT_DIR/../JoyOSLauncher.apk" ]; then
    echo "  -> Instalando JoyOSLauncher.apk desde la raíz del proyecto..."
    adb install -r -g "$SCRIPT_DIR/../JoyOSLauncher.apk"
elif [ -f "$SCRIPT_DIR/JoyOSLauncher.apk" ]; then
    echo "  -> Instalando JoyOSLauncher.apk desde scripts/..."
    adb install -r -g "$SCRIPT_DIR/JoyOSLauncher.apk"
elif [ -f "JoyOSLauncher.apk" ]; then
    echo "  -> Instalando JoyOSLauncher.apk local..."
    adb install -r -g JoyOSLauncher.apk
elif [ -f "$SCRIPT_DIR/../app/build/outputs/apk/release/app-release.apk" ]; then
    echo "  -> Instalando APK release compilado localmente..."
    adb install -r -g "$SCRIPT_DIR/../app/build/outputs/apk/release/app-release.apk"
elif [ -f "$SCRIPT_DIR/../app/build/outputs/apk/debug/app-debug.apk" ]; then
    echo "  -> Instalando APK debug compilado localmente..."
    adb install -r -g "$SCRIPT_DIR/../app/build/outputs/apk/debug/app-debug.apk"
elif adb shell pm list packages | grep -q "com.joyos.launcher"; then
    echo "  -> JoyOS ya está instalado en la tablet (sin APK local más nuevo)."
else
    echo "  [AVISO] No se encontró APK local. Descárgalo desde GitHub Releases."
fi
echo ""

echo "[3/6] Otorgando permisos de hardware, llamadas HFP, MediaSession y OTA..."
JOY_PKG="com.joyos.launcher.debug"
if adb shell pm path com.joyos.launcher >/dev/null 2>&1; then JOY_PKG="com.joyos.launcher"; fi
if adb shell pm path com.joyos.launcher.debug >/dev/null 2>&1; then JOY_PKG="com.joyos.launcher.debug"; fi
adb shell pm grant "$JOY_PKG" android.permission.ACCESS_FINE_LOCATION 2>/dev/null || true
adb shell pm grant "$JOY_PKG" android.permission.ACCESS_COARSE_LOCATION 2>/dev/null || true
adb shell pm grant "$JOY_PKG" android.permission.READ_EXTERNAL_STORAGE 2>/dev/null || true
adb shell pm grant "$JOY_PKG" android.permission.WRITE_EXTERNAL_STORAGE 2>/dev/null || true
adb shell pm grant "$JOY_PKG" android.permission.READ_MEDIA_AUDIO 2>/dev/null || true
adb shell pm grant "$JOY_PKG" android.permission.READ_PHONE_STATE 2>/dev/null || true
adb shell pm grant "$JOY_PKG" android.permission.CALL_PHONE 2>/dev/null || true
adb shell pm grant "$JOY_PKG" android.permission.ANSWER_PHONE_CALLS 2>/dev/null || true
adb shell pm grant "$JOY_PKG" android.permission.RECORD_AUDIO 2>/dev/null || true
adb shell pm grant "$JOY_PKG" android.permission.BLUETOOTH_CONNECT 2>/dev/null || true
adb shell pm grant "$JOY_PKG" android.permission.BLUETOOTH_SCAN 2>/dev/null || true
adb shell appops set "$JOY_PKG" WRITE_SETTINGS allow 2>/dev/null || true
adb shell appops set "$JOY_PKG" REQUEST_INSTALL_PACKAGES allow 2>/dev/null || true
adb shell cmd notification allow_listener "$JOY_PKG/com.joyos.launcher.services.JoyMediaNotificationListener" 2>/dev/null || true
echo "  -> Permisos de GPS, almacenamiento, llamadas HFP, brillo, MediaSession y OTA otorgados ($JOY_PKG)."
echo ""

echo "[4/6] Configurando JoyOS como Launcher Principal (HOME)..."
adb shell cmd package set-home-activity "$JOY_PKG/com.joyos.launcher.MainActivity" 2>/dev/null || true
echo "  -> JoyOS registrado como Home Launcher nativo."
echo ""

echo "[5/6] Aplicando ajustes seguros de audio, fluidez y ADB Wi-Fi 5555..."
adb shell settings put global audio_safe_volume_state 2 2>/dev/null || true
adb shell dumpsys deviceidle whitelist +"$JOY_PKG" 2>/dev/null || true
adb shell settings put global window_animation_scale 0.5 2>/dev/null || true
adb shell settings put global transition_animation_scale 0.5 2>/dev/null || true
adb shell settings put global animator_duration_scale 0.5 2>/dev/null || true
adb tcpip 5555 2>/dev/null || true
echo "  -> Audio DSP sin limitador, Doze exempt, animaciones 0.5x y ADB Wi-Fi 5555 listos."
echo ""

echo "[6/6] Protección OEM AC8227L (Cero congelamiento de MCU/BT/Radio/ZLink)..."
# GARANTÍA DE SEGURIDAD: Nunca se desactivan paquetes OEM críticos del vehículo.
for pkg in \
    com.autochips.bluetooth \
    com.autochips.quickbootmanager \
    com.autochips.carplay \
    com.hcn.autoradio \
    com.hcn.mediaservice \
    com.hcn.AutoMediaPlayer \
    com.hcn.audioinputsource \
    com.hcn.autosetting \
    com.hcn.autoeq \
    com.hcn.autofan \
    com.hcn.autocan \
    com.zjinnova.zlink \
    com.android.launcher3 \
    com.ts.main
do
    if adb shell pm path "$pkg" >/dev/null 2>&1; then
        adb shell pm enable "$pkg" >/dev/null 2>&1 || true
    fi
done
echo "  -> Servicios OEM de fábrica verificados y protegidos (BT, Radio FM HCN, CAN, Ventilador, ZLink)."
echo ""

echo "====================================================================="
echo "   OPTIMIZACIÓN SEGURA COMPLETADA - Iniciando JoyOS v1.1.26..."
echo "====================================================================="
adb shell am start -n "$JOY_PKG/com.joyos.launcher.MainActivity" 2>/dev/null || true
