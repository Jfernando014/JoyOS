# JoyOS — Memoria y Reglas del Proyecto (Antigravity Workspace Rules)

> **Proyecto:** **JoyOS** — Launcher Automotriz Nativo (`HOME` Android) y Suite de Telemetría para **Chevrolet Joy 1.4L 8V**  
> **Carpeta oficial:** `D:\J Fernando\Yo\Proyectos\JoyOS`  
> **Repositorio Git:** `https://github.com/Jfernando014/JoyOS.git` (`dev` = desarrollo/CI, `main` = OTA Release automático)  
> **Versión en producción (`main`):** `v1.1.22` (`versionCode = 35`, `applicationId = com.joyos.launcher.debug`)  
> **Referencia profunda (protocolos, AIDL HCN, PIDs OBD2 e historial v1.1.0–v1.1.22):** lee `docs/JOYOS_MEMORY.md` cuando necesites detalles históricos o de bajo nivel.

---

## 1. Idioma, Estilo y Contexto del Usuario

- Responde siempre en **español**, de forma clara, concisa y directa, usando enlaces clicables `file:///` a los archivos modificados.
- **Usuario y perfiles reales:** Propietario **JFer** (teléfono `JF5RCHO`), segundo conductor (hermano, `S23 Ultra de FernandoP`). Ciudad por defecto: **Popayán, Colombia**.
- **Vehículo:** **Chevrolet Joy 1.4L 8V** (gasolina, aspirado natural con carga inteligente **GM RVC**; ralentí típico: carga motor `19%–22%`, batería `12.4V` apagado / `12.5V–13.3V` en modo RVC Eco / `13.4V–14.8V` bajo carga activa). Nombre Bluetooth del radio: `"The white"` (PIN `1234`).

---

## 2. Perfil Real de Hardware Verificado (Dump REA en Producción)

NO asumas Android moderno ni hardware genérico. Toda solución debe respetar exactamente esta unidad:

- **Radio / Tablet 9":** HCN / AutoChips **AC8227L** (`MODEL: 8227L_demo`, `DISPLAY: full_8227L_demo-user 13.1 011019 1710206098 test-keys`, MCU `CVD1810-WJ`, panel `YT090IBNK12018`, resolución `1024×600` horizontal).
- **Sistema Operativo / WebView:** **Android 8.1 Oreo (API 27)** con **WebView Chrome 61** (motor JS **ES2017** únicamente).
- **Chip inalámbrico:** **MediaTek MT6625L** (antena única compartida 2.4 GHz para Wi-Fi + Bluetooth Classic A2DP/HFP + BLE). Es muy sensible a contención entre escaneo BLE y streaming A2DP.
- **Escáner OBD2 real:** **Vgate iCar Pro BLE 4.0 Dual** (`IOS-Vlink` en BLE GATT / `Android-Vlink` en SPP). Debe priorizarse **BLE 4.0**, ya que la app OEM `com.autochips.bluetooth` bloquea el diálogo nativo de emparejamiento SPP.
- **Paquetes OEM reales detectados en esta unidad:**
  - Radio FM: `com.hcn.autoradio` (servicio exportado `com.hcn.autoradio.service.FMPlugService`, `.RadioMain`, `.FMRadio`).
  - Bluetooth: `com.autochips.bluetooth` (`uid:android.uid.system`, `.MainBluetoothActivity`, `.BtMusicActivity`, `.BtPhonebookActivity`, `.BtDialPadActivity`).
  - Audio / Media / Ajustes / EQ / Ventilador / CarPlay: `com.hcn.audioinputsource`, `com.hcn.AutoMediaPlayer`, `com.hcn.mediaservice`, `com.hcn.autosetting`, `com.hcn.autoeq`, `com.hcn.autofan`, `com.hcn.autocan`, `com.zjinnova.zlink`.
  - Bloat de fábrica: ~60 APKs `com.hcn.auto.theme.*` (filtrar siempre de listados OEM).
  - Nodos de kernel: `/dev/ttyMT0..3` (`/dev/ttyMT1` rw), `/dev/ttyS0..2`, `/dev/fm`.

---

## 3. Invariantes Críticas de Ingeniería (NO Romper)

1. **Compatibilidad 100% Chrome 61 (ES2017) y Offline:**
   - **PROHIBIDO** usar optional chaining (`?.`), nullish coalescing (`??`), `String.prototype.replaceAll`, `.at()`, CSS `:where()`, CSS `inset:`, ni clases Tailwind sin compilar en `joy_os_v1_production.html`.
   - Todos los assets críticos (`fonts`, `leaflet.js`, `leaflet.css`) deben funcionar 100% offline.

2. **Espejo Byte-a-Byte del Frontend:**
   - `joy_os_v1_production.html` y `app/src/main/assets/www/index.html` deben ser **siempre idénticos byte a byte**. Después de editar la UI, sincroniza inmediatamente ambos archivos.

3. **Continuidad de Firma OTA y Sincronización de Versión (6 archivos):**
   - **NUNCA** cambiar `applicationIdSuffix = ".debug"` ni `app/joyos-debug.keystore` en el build `release` de `app/build.gradle.kts`; cambiar la firma rompe las actualizaciones OTA instaladas en el carro.
   - Todo cambio de versión (`versionName` / `versionCode`) debe actualizar las **6 ubicaciones**:
     1. `app/build.gradle.kts` (`versionCode`, `versionName`)
     2. `app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt`
     3. `app/src/main/java/com/joyos/launcher/MainActivity.kt`
     4. `app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt`
     5. `joy_os_v1_production.html` (`JOYOS_VERSION` y etiquetas de versión)
     6. `app/src/main/assets/www/index.html` (espejo exacto)

4. **Protección del Sintonizador FM HCN (`HcnRadioController.kt`):**
   - **Lazy-bind obligatorio:** NUNCA enlazar `FMPlugService` en el arranque en frío del launcher (protege el arranque limpio de BT A2DP).
   - **PROHIBIDO invocar `gotoFreqIndex` (tx #16):** corrompe las memorias FM de fábrica del vehículo.
   - Mantener cooldown en `requestPlayAudio()` y pausa/silencio limpio de BT al pasar a Radio FM.

5. **Estabilidad Bluetooth y Coexistencia MT6625L (BT A2DP + BLE OBD2 + DSP):**
   - **PROHIBIDO llamar `setPriority(device, 0)` / `PRIORITY_OFF`** sobre teléfonos (Android 8.1 bloquea permanentemente futuras reconexiones).
   - Reconocer siempre `Vlink` / `iCar` / `OBD` en receptores ACL/perfiles para no disparar reconexiones A2DP falsas ni desconectar música al conectar/desconectar el OBD2.
   - Mantener `bridge.isBtMediaPlayingNow()` cableado a `ObdBleManager.isA2dpSinkStreamingNow()`, prioridad BLE `CONNECTION_PRIORITY_LOW_POWER`, supresión de `startScan` BLE activo cuando suena música y hay MAC guardada, backoff `30–90s`, cadencia GATT `85ms`/`780ms`, `emptyCycles >= 14`, e histéresis de `JoyAudioDspEngine` (`>= 30 mB` / `1.8s`).
   - **PROHIBIDO abrir WebAudio `AudioContext` en WebView nativo** (`playAlertChime` usa solo alertas visuales mientras haya BT/Radio/llamada y `AndroidBridge.playNonIntrusiveAlertTone` sobre `STREAM_NOTIFICATION` sin AudioFocus cuando la cabina está en silencio; Chromium 61 WebAudio secuestra `STREAM_MUSIC` y corta `com.autochips.bluetooth`).
   - **NO tumbar telemetría** (OBD2, GPS, TPMS) en `onPause`/`onStop` ni al pulsar el botón físico Home o abrir ajustes del sistema.

6. **Bloqueo de Auto-Zoom y Resiliencia en WebView:**
   - Mantener siempre `<meta name="viewport" content="width=1040, user-scalable=no" />`, `setSupportZoom(false)` en `MainActivity.kt`, listener `OnGlobalLayoutListener` para colapso de teclado IME (`resetWebViewScaleAndScroll()`), `resetJoyViewportScale()` en JS y autorrecuperación `onRenderProcessGone()` ante OOM (sin tumbar OBD2/GPS/TPMS).

7. **Blindaje de Procesos OEM, Caché LRU de Mapas y Controles Físicos:**
   - Usar siempre `JoyHardwareOptimizer.isProtectedProcess()` al liberar RAM (protege `com.hcn.*`, `com.autochips.*`, `com.zjinnova.zlink`, Waze, Maps, Spotify, YT Music); NUNCA ejecutar `pm disable-user` en scripts ADB.
   - Mantener tope LRU de `150 MB` (`120 MB` tras poda) y limpieza de `.tmp` en `mapTileCacheDir`.
   - En `dispatchKeyEvent()`, observar teclas físicas/timón sin bloquear ni tragar eventos (`return super.dispatchKeyEvent(event)`).

---

## 4. Arquitectura de Archivos Clave

| Archivo | Responsabilidad |
|---|---|
| `joy_os_v1_production.html` ↔ `app/src/main/assets/www/index.html` | UI completa offline (Inicio, Cockpit, Música BT/FM/USB, Mapa Leaflet+OSRM, Ajustes, Salvapantallas, Modal Checkup OBD2) |
| `app/src/main/java/com/joyos/launcher/MainActivity.kt` | WebView acelerado por hardware, ciclo de vida persistente, AVRCP/BT/BACKCAR, IME zoom reset |
| `app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt` | Puente `@JavascriptInterface` JS ↔ Kotlin (apps, BT, Radio FM, OBD2, TPMS, GPS, DSP, batería teléfono, OTA, REA) |
| `app/src/main/java/com/joyos/launcher/services/ObdBleManager.kt` | Motor ELM327 Dual BLE/SPP, coexistencia A2DP, marchas/reversa, y Checkup OBD2 Pre-Viaje completo |
| `app/src/main/java/com/joyos/launcher/services/HcnRadioController.kt` | Controlador nativo FM HCN (`FMPlugService` raw Parcel 25-tx/31-tx + `RadioPlayer` RDS) |
| `app/src/main/java/com/joyos/launcher/services/OemBluetoothRouter.kt` | Enrutamiento BT OEM (`com.autochips.bluetooth`), perfiles por conductor, recuperación BT y reset seguro |
| `app/src/main/java/com/joyos/launcher/services/PhoneTelemetryServer.kt` | Servidor local HTTP + UDP Broadcast `:8765` para batería exacta 1% y carga ⚡ por Wi-Fi/Hotspot |
| `app/src/main/java/com/joyos/launcher/services/JoyAudioDspEngine.kt` | EQ 5 bandas, BassBoost, Loudness y Virtualizer con histéresis anti-cortes |
| `app/src/main/java/com/joyos/launcher/services/GpsTelemetryManager.kt` | Velocidad GPS híbrida `2 Hz`, rumbo, distancia Trip y sincronización de reloj confiable |
| `app/src/main/java/com/joyos/launcher/services/TpmsUsbReceiver.kt` | Decodificador USB-Serial 433.92 MHz (Jansite/CH340/CP210x/FTDI) |
| `app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt` | OTA vía GitHub Releases (`JoyOSLauncher.apk`) + respaldo en Descargas |
| `app/src/main/java/com/joyos/launcher/services/JoyMediaNotificationListener.kt` & `JoyMediaArtworkHelper.kt` | Metadatos multimedia, carátulas offline y estado real de reproducción |
| `app/src/main/java/com/joyos/launcher/services/JoyHardwareOptimizer.kt` | Optimización in-app RAM/animaciones/audio seguro/ADB + inspector REA |
| `tests/run_all.mjs` | Ejecutor unificado de las **24 suites canónicas de verificación** |
| `.github/workflows/build-apk.yml` | CI Gradle + JDK 17 (`assembleRelease` en `dev`/`main`; publica Release OTA solo en `main`) |

---

## 5. Flujo Obligatorio de Trabajo, Pruebas y Release

1. **Rama de trabajo:** Trabajar siempre en **`dev`**.
2. **Commits atómicos limpios:** Separar cambios lógicos (`fix(...)`, `feat(...)`, `refactor(...)`, `test(...)`) y dejar el incremento de versión en un commit final dedicado (`chore(release): bump version to vX.Y.Z (versionCode N)`).
3. **Verificación obligatoria antes de push:**
   - Ejecutar `node tests/run_all.mjs` desde la raíz del repositorio y confirmar **100% PASS** (actualmente `24/24 PASS`).
   - Al añadir nuevas funciones o correcciones críticas, crear una nueva suite `tests/verify_vXXXX_<tema>.mjs` y agregarla a `tests/run_all.mjs`.
4. **CI y Merge a `main`:**
   - Hacer `git push origin dev` y verificar que el workflow de GitHub Actions (`build-apk.yml`) compile en verde.
   - **NUNCA hacer merge de `dev` → `main` ni push a `main` sin confirmación explícita del usuario**, ya que `main` dispara automáticamente una Release OTA hacia la tablet del carro.
