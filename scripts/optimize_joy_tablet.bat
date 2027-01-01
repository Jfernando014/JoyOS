@echo off
chcp 65001 >nul
setlocal EnableDelayedExpansion
title Optimizador Seguro AC8227L - JoyOS v1.1.28 Chevrolet Joy
cls
echo =====================================================================
echo    JoyOS v1.1.28 - OPTIMIZADOR SEGURO DE HARDWARE, PERMISOS Y AUDIO
echo    Chevrolet Joy 1.4L 8V · Unidad AC8227L (Android 8.1 · 1024x600)
echo =====================================================================
echo.

:: Localizar o descargar motor ADB automáticamente
set "ADB_CMD="
where adb >nul 2>&1
if %errorlevel% equ 0 (
    set "ADB_CMD=adb"
) else if exist "%~dp0platform-tools\adb.exe" (
    set "ADB_CMD=%~dp0platform-tools\adb.exe"
) else (
    echo [0/6] Descargando motor oficial Android ADB ^(Google Platform-Tools^)...
    powershell -Command "Invoke-WebRequest -Uri 'https://dl.google.com/android/repository/platform-tools-latest-windows.zip' -OutFile '%~dp0platform-tools.zip'; Expand-Archive -Path '%~dp0platform-tools.zip' -DestinationPath '%~dp0' -Force; Remove-Item '%~dp0platform-tools.zip' -Force"
    if exist "%~dp0platform-tools\adb.exe" (
        set "ADB_CMD=%~dp0platform-tools\adb.exe"
        echo   -> Motor ADB instalado correctamente en scripts\platform-tools.
    ) else (
        echo [ERROR] No se pudo descargar ADB. Verifica tu conexion a Internet.
        pause
        exit /b 1
    )
)

:CHECK_CONNECTION
echo [1/6] Verificando conexion ADB con la pantalla/tablet...
"%ADB_CMD%" devices > "%~dp0adb_check.tmp"
findstr /R /C:"[0-9a-zA-Z].*device$" "%~dp0adb_check.tmp" | findstr /V /C:"List of devices" >nul
if %errorlevel% neq 0 (
    del "%~dp0adb_check.tmp" >nul 2>&1
    echo.
    echo [AVISO] No se detecto ninguna pantalla/tablet autorizada en este momento.
    echo.
    echo   Como deseas conectarla?
    echo   [1] Por Cable USB ^(Conecta el cable de datos y acepta "Permitir depuracion USB"^)
    echo   [2] Por Wi-Fi sin cables ^(Ingresa la IP de la pantalla en el mismo Wi-Fi/Hotspot^)
    echo   [3] Salir
    echo.
    set /p MODO_CON="Elige una opcion (1/2/3): "
    if "!MODO_CON!"=="1" (
        echo.
        goto CHECK_CONNECTION
    ) else if "!MODO_CON!"=="2" (
        echo.
        set /p IP_TABLET="Escribe la IP de la tablet (ej. 192.168.43.100:5555): "
        echo   -> Conectando a !IP_TABLET!...
        "%ADB_CMD%" connect !IP_TABLET!
        timeout /t 2 >nul
        goto CHECK_CONNECTION
    ) else (
        exit /b 1
    )
)
del "%~dp0adb_check.tmp" >nul 2>&1
echo   -> Tablet conectada y autorizada correctamente.
echo.

echo [2/6] Instalando / Actualizando JoyOSLauncher.apk (v1.1.28)...
if exist "%~dp0..\JoyOSLauncher.apk" (
    echo   -> Instalando JoyOSLauncher.apk desde la raiz del proyecto...
    "%ADB_CMD%" install -r -g "%~dp0..\JoyOSLauncher.apk"
) else if exist "%~dp0JoyOSLauncher.apk" (
    echo   -> Instalando JoyOSLauncher.apk desde scripts\...
    "%ADB_CMD%" install -r -g "%~dp0JoyOSLauncher.apk"
) else if exist "JoyOSLauncher.apk" (
    echo   -> Instalando JoyOSLauncher.apk local...
    "%ADB_CMD%" install -r -g "JoyOSLauncher.apk"
) else if exist "%~dp0..\app\build\outputs\apk\release\app-release.apk" (
    echo   -> Instalando APK release compilado localmente...
    "%ADB_CMD%" install -r -g "%~dp0..\app\build\outputs\apk\release\app-release.apk"
) else if exist "%~dp0..\app\build\outputs\apk\debug\app-debug.apk" (
    echo   -> Instalando APK debug compilado localmente...
    "%ADB_CMD%" install -r -g "%~dp0..\app\build\outputs\apk\debug\app-debug.apk"
) else (
    echo   -> Descargando ultima release oficial de JoyOSLauncher.apk desde GitHub...
    powershell -Command "Invoke-WebRequest -Uri 'https://github.com/Jfernando014/JoyOS/releases/latest/download/JoyOSLauncher.apk' -OutFile '%~dp0..\JoyOSLauncher.apk'"
    "%ADB_CMD%" install -r -g "%~dp0..\JoyOSLauncher.apk"
)
echo.

echo [3/6] Otorgando permisos de hardware, llamadas HFP, MediaSession y OTA...
set "JOY_PKG=com.joyos.launcher.debug"
"%ADB_CMD%" shell pm path com.joyos.launcher >nul 2>&1
if %errorlevel% equ 0 set "JOY_PKG=com.joyos.launcher"
"%ADB_CMD%" shell pm path com.joyos.launcher.debug >nul 2>&1
if %errorlevel% equ 0 set "JOY_PKG=com.joyos.launcher.debug"
"%ADB_CMD%" shell pm grant !JOY_PKG! android.permission.ACCESS_FINE_LOCATION >nul 2>&1
"%ADB_CMD%" shell pm grant !JOY_PKG! android.permission.ACCESS_COARSE_LOCATION >nul 2>&1
"%ADB_CMD%" shell pm grant !JOY_PKG! android.permission.READ_EXTERNAL_STORAGE >nul 2>&1
"%ADB_CMD%" shell pm grant !JOY_PKG! android.permission.WRITE_EXTERNAL_STORAGE >nul 2>&1
"%ADB_CMD%" shell pm grant !JOY_PKG! android.permission.READ_MEDIA_AUDIO >nul 2>&1
"%ADB_CMD%" shell pm grant !JOY_PKG! android.permission.READ_PHONE_STATE >nul 2>&1
"%ADB_CMD%" shell pm grant !JOY_PKG! android.permission.CALL_PHONE >nul 2>&1
"%ADB_CMD%" shell pm grant !JOY_PKG! android.permission.ANSWER_PHONE_CALLS >nul 2>&1
"%ADB_CMD%" shell pm grant !JOY_PKG! android.permission.RECORD_AUDIO >nul 2>&1
"%ADB_CMD%" shell pm grant !JOY_PKG! android.permission.BLUETOOTH_CONNECT >nul 2>&1
"%ADB_CMD%" shell pm grant !JOY_PKG! android.permission.BLUETOOTH_SCAN >nul 2>&1
"%ADB_CMD%" shell appops set !JOY_PKG! WRITE_SETTINGS allow >nul 2>&1
"%ADB_CMD%" shell appops set !JOY_PKG! REQUEST_INSTALL_PACKAGES allow >nul 2>&1
"%ADB_CMD%" shell cmd notification allow_listener !JOY_PKG!/com.joyos.launcher.services.JoyMediaNotificationListener >nul 2>&1
echo   -> Permisos GPS, almacenamiento, llamadas HFP, brillo, MediaSession y OTA activos (!JOY_PKG!).
echo.

echo [4/6] Configurando JoyOS como Launcher Principal (HOME)...
"%ADB_CMD%" shell cmd package set-home-activity !JOY_PKG!/com.joyos.launcher.MainActivity >nul 2>&1
echo   -> JoyOS registrado como Home Launcher nativo.
echo.

echo [5/6] Aplicando ajustes seguros de audio, fluidez y ADB Wi-Fi 5555...
:: Elimina limitador seguro de volumen para ganancia limpia hacia el amplificador
"%ADB_CMD%" shell settings put global audio_safe_volume_state 2 >nul 2>&1
:: Exime a JoyOS de Doze para proteger telemetria OBD2/GPS/TPMS persistente
"%ADB_CMD%" shell dumpsys deviceidle whitelist +!JOY_PKG! >nul 2>&1
:: Acelera escalas de transicion a 0.5x para respuesta rapida en AC8227L
"%ADB_CMD%" shell settings put global window_animation_scale 0.5 >nul 2>&1
"%ADB_CMD%" shell settings put global transition_animation_scale 0.5 >nul 2>&1
"%ADB_CMD%" shell settings put global animator_duration_scale 0.5 >nul 2>&1
:: Abre puerto 5555 para futuras sesiones ADB inalambricas
"%ADB_CMD%" tcpip 5555 >nul 2>&1
echo   -> Audio DSP sin limitador, Doze exempt, animaciones 0.5x y ADB Wi-Fi 5555 listos.
echo.

echo [6/6] Proteccion OEM AC8227L (Cero congelamiento de MCU/BT/Radio/ZLink)...
:: GARANTIA DE SEGURIDAD: NUNCA se congelan ni desactivan paquetes OEM criticos del vehiculo.
:: Si anteriormente fueron desactivados, se asegura que permanezcan habilitados.
for %%P in (
    com.autochips.bluetooth
    com.autochips.quickbootmanager
    com.autochips.carplay
    com.hcn.autoradio
    com.hcn.mediaservice
    com.hcn.AutoMediaPlayer
    com.hcn.audioinputsource
    com.hcn.autosetting
    com.hcn.autoeq
    com.hcn.autofan
    com.hcn.autocan
    com.zjinnova.zlink
    com.android.launcher3
    com.ts.main
) do (
    "%ADB_CMD%" shell pm path %%P >nul 2>&1
    if !errorlevel! equ 0 (
        "%ADB_CMD%" shell pm enable %%P >nul 2>&1
    )
)
echo   -> Servicios OEM de fabrica verificados y protegidos (BT, Radio FM HCN, CAN, Ventilador, ZLink).
echo.

echo =====================================================================
echo    OPTIMIZACION SEGURA COMPLETADA - Iniciando JoyOS v1.1.28...
echo =====================================================================
"%ADB_CMD%" shell am start -n !JOY_PKG!/com.joyos.launcher.MainActivity >nul 2>&1
echo.
pause
