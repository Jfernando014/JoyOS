# JoyOS — Memoria Técnica Completa, Protocolos e Historial de Releases

> Documento de referencia profunda del proyecto **JoyOS** (`D:\J Fernando\Yo\Proyectos\JoyOS`).  
> Complementa a `GEMINI.md` (reglas activas cargadas automáticamente en cada sesión de Antigravity).

---

## 1. Reporte REA Real del Hardware (Chevrolet Joy — Unidad AC8227L)

Datos extraídos directamente con el Inspector REA de JoyOS sobre la radio instalada en el vehículo:

- **Modelo / Build:** `MODEL: 8227L_demo` | `BOARD: unknown` | `DISPLAY: full_8227L_demo-user 13.1 011019 1710206098 test-keys` (Android 8.1 Oreo real API 27, falso string 13.1 en ro.build.display.id).
- **MCU / Panel:** `CVD1810-WJ` / `YT090IBNK12018` (`1024×600`, 9").
- **Chip Wi-Fi / BT / BLE:** MediaTek `MT6625L` (antena única 2.4 GHz compartida).
- **Nodos de dispositivo:** `/dev/ttyMT0`, `/dev/ttyMT1` (`rw`), `/dev/ttyMT2`, `/dev/ttyMT3`, `/dev/ttyS0`, `/dev/ttyS1`, `/dev/ttyS2`, `/dev/fm`.
- **Radio OEM (`com.hcn.autoradio`):**
  - APK: `/system/app/AutoRadio/AutoRadio.apk`
  - Servicio exportado: `com.hcn.autoradio.service.FMPlugService`
  - Receptor: `com.hcn.autoradio.RadioMediaButtonReceiver`
  - Actividades: `com.hcn.autoradio.RadioMain`, `com.hcn.autoradio.FMRadio`
- **Bluetooth OEM (`com.autochips.bluetooth`, `uid:android.uid.system`):**
  - APK: `/system/app/BTSuite/BTSuite.apk`
  - Receptores: `BluetoothReceiver`, `AuthenticationReceiver`, `MediaButtonReceiver`
  - Actividades: `MainBluetoothActivity`, `BtMusicActivity`, `BtPhonebookActivity`, `BtDialPadActivity`
- **Otros paquetes OEM clave:**
  - `com.hcn.AutoMediaPlayer` (`LocalService`, `MusicPlayerUiActivity`, `VideoPlayerUiActivity`, `com.hcn.eq.EQMainUI`)
  - `com.hcn.audioinputsource`, `com.hcn.autosetting`, `com.hcn.autoeq`, `com.hcn.autofan`, `com.hcn.autocan`, `com.hcn.mediaservice`, `com.autochips.quickbootmanager`, `com.zjinnova.zlink`
  - ~60 APKs de temas (`com.hcn.auto.theme.g*`, `a*`, `md*`, `xt*`, `first`) — siempre filtrados de la vista de ajustes.

---

## 2. Contratos y Protocolos Nativos Clave

### 2.1 Radio FM Nativa HCN (`HcnRadioController.kt`)
- **Servicio:** `com.hcn.autoradio.service.FMPlugService` (actions `com.hcn.autoradio.FM_PLUG_SERVICE` / `com.hcn.radio.FM_PLUG_SERVICE`, wake broadcast `com.hcn.autoradio.FMRADIO_START`).
- **Descriptores Binder raw Parcel:**
  - `com.hcn.autoradio.IRadioServiceAPI`
  - `com.hcn.autoradio.IRadioCallBack`
- **Autodetección de contrato:** Sondeo de solo lectura en tx `#26` (`IsSeek`): si responde válido usa contrato **31-tx (V31)**; si falla usa **25-tx (MT8163/AC8227L)**.
- **Transacciones compartidas (1..15):** `1` registerClientBinder, `2` unregisterClientBinder, `3` registerCallback, `4` unregisterCallback, `9` seekDown, `10` seekUp, `11` manualUp, `12` manualDown, `14` gotoFreq, `15` gotoFreqStr.
- **Regla de seguridad absoluta:** **NUNCA** llamar tx `#16` (`gotoFreqIndex`) para no dañar las memorias de emisoras de fábrica.
- **Eventos `IRadioCallBack.onEvent(code, data)`:** `100` Freq, `101` Band, `102` Stereo, `103` RDS Name (PS), `104` RDS Text (RT), `105` RDS PTY, `106` DX/Local.
- **Reflexión opcional `android.radio.RadioPlayer`:** Eventos `0x26` PS, `0x29` RT, `0x22` PTY + mute hardware.

### 2.2 Batería Exacta del Teléfono (`PhoneTelemetryServer.kt`)
- **Puerto local:** `8765` (HTTP `ServerSocket` + UDP Broadcast `DatagramSocket`), ventana de frescura `12 minutos`.
- **Modos visuales en JoyOS:**
  - **Solo Bluetooth (sin Hotspot/endpoint fresco):** Oculta el porcentaje impreciso (HFP solo reporta saltos de 10%) y muestra un ícono visual de batería codificado por color: **verde** (`> 30%`) o **amarillo** (`<= 30%`).
  - **Con Wi-Fi / Hotspot + endpoint activo:** Muestra porcentaje exacto al **1%** e ícono de rayo **⚡** cuando está cargando.
- **Endpoints compatibles (MacroDroid, Tasker, Samsung Routines, iOS Shortcuts, curl):**
  - `GET http://<ip-tablet>:8765/phone?batt=73&charging=1`
  - `POST http://<ip-tablet>:8765/phone` con JSON `{"batt":73,"charging":true}` o form `batt=73&charging=1`
  - `GET http://<ip-tablet>:8765/ping`
  - `UDP 255.255.255.255:8765` con `JOYOS:73:1`, JSON o query string (funciona aunque cambie la IP del Hotspot).

### 2.3 Diagnóstico y Balance OBD2 Pre-Viaje (`ObdBleManager.kt`)
- **Adaptador:** Vgate iCar Pro BLE 4.0 Dual (nota: el LED rojo queda encendido al apagar el carro pero entra en modo reposo ultra-bajo consumo ~3 mA tras ~30 min sin actividad de bus, no drena una batería sana).
- **PIDs consultados en `requestFullHealthCheckup()`:**
  - `0101`: Luz MIL, conteo de códigos y 7 monitores de emisiones (Readiness).
  - `03` / `07` / `0A`: Códigos DTC confirmados, pendientes y permanentes.
  - `ATRV` + `0142`: Voltaje OBD2 vs ECU, caída de voltaje y estado de batería/alternador.
  - `0105`, `010F`, `011F`: Refrigerante, aire de admisión, tiempo de encendido y termostato.
  - `0106`, `0107`: Ajustes de mezcla STFT y LTFT (Banco 1).
  - `010B`, `0114`, `0133`: Presión múltiple MAP, sensor O2 B1S1 y presión barométrica/altitud.
  - `012F`, `0121`, `0131`, `0130`, `0902`: Nivel combustible, km con MIL, km/calentamientos desde borrado, VIN.
- **Salida:** Puntaje `0–100`, veredicto (`APTO PARA VIAJE` / `REVISAR ANTES DE VIAJAR` / `NO RECOMENDADO`), categorías detalladas y recomendaciones en español en el modal `#obd-checkup-overlay` (accesible desde Cockpit y Ajustes).
- **Lecturas base normales en Chevrolet Joy 1.4L 8V:**
  - Carga motor ralentí (sin A/C): `19%–22%` (sano; con A/C sube a `25%–35%`).
  - Batería apagado (KOEO): `12.4V` (~75% carga, normal); con motor encendido debe subir a `13.8V–14.5V` (alternador cargando).

### 2.4 Blindaje Anti-Cortes de Audio BT A2DP (MT6625L)
- `MainActivity` conecta `bridge.isBtMediaPlayingNow()` al callback `isA2dpSinkStreamingNow()` de `ObdBleManager`.
- Mientras suena música BT y existe MAC OBD guardada, se suprime el escaneo BLE activo (`startScan`), usando conexión directa al dispositivo guardado con backoff `30s → 90s`.
- Durante streaming A2DP: `CONNECTION_PRIORITY_LOW_POWER`, pausas entre comandos GATT de `85ms` y ciclo de `780ms`, tolerancia de `emptyCycles >= 14` antes de declarar desconexión.
- `JoyAudioDspEngine` aplica histéresis (`>= 30 mB` / `1.8s`) para evitar re-escribir parámetros DSP innecesariamente y cortar el buffer.
- `OemBluetoothRouter` evita doble invocación de `activateBtAudioSink`, no usa tormentas de timers exponenciales y nunca llama `setPriority(device, 0)`.

---

## 3. Historial de Releases Publicadas (`v1.1.0` → `v1.1.27`)

| Versión | `versionCode` | Commit `main` / `dev` | Resumen de Cambios Clave |
|---|---|---|---|
| `v1.1.0` | `13` | Base producción | Launcher HOME 1024×600, Mapa Leaflet+OSRM, Salvapantallas, DSP 5 bandas, PIN Valet, OTA GitHub Releases |
| `v1.1.1` | `14` | `db398be` | Fixes Chrome 61/Dark mode, BT audio/DSP/queue/seek, caché tiles mapa, OTA APK-aware |
| `v1.1.2` | `15` | `564bb39` | Tiles mapa Google/ArcGIS/OSM sin API key + caché |
| `v1.1.3` | `16` | `fa2e1fd` | Escala prototipo `1040px`, títulos MP3 locales, separación audio focus BT vs local, sync mute/volumen |
| `v1.1.4` | `17` | `fdd53a4` | Rendimiento mapa, boot→perfil, barra OTA, acentos claros, reloj y caché carátulas offline + keystore OTA persistente |
| `v1.1.5` | `18` | `2219878` | Reloj confiable GPS, notificaciones deduplicadas, FM por ciudad, BT por perfil, arranque sin flash |
| `v1.1.6` | `19` | `4737a3f` | R8 release slimming (~750 KB), eliminación Material/AppCompat/TailwindJS, dedup PNG 409KB, `OemBluetoothRouter`, caché RAM de tiles |
| `v1.1.7` | `20` | `6456153` | Congelación de segundero BT al interrumpirse audio, polling AVRCP para auto-avance de canciones, rutas reales OSRM por carretera |
| `v1.1.8` | `21` | `5dd76ac` | Escáner OBD2/BT dual integrado en app, prioridad BLE 4.0 para Vgate iCar Pro y emparejamiento Auto-PIN `1234` |
| `v1.1.9` | `22` | `1f32090` | Cockpit Pro ECU + escáner DTC, marchas/velocidad reales, auto-limpieza de navegación al llegar, ajustes rápidos y persistencia BT por perfil |
| `v1.1.10` | `23` | `a8fe667` | Telemetría persistente al pulsar Home/cambiar app, marcha Reversa (`R`) vía MCU BACKCAR, protección anti-lockout `PRIORITY_OFF`, enrutamiento BT OEM y fallback de reinicio |
| `v1.1.11` | `24` | `079962f` | Reconocimiento Vlink/iCar en ACL, prioridad BLE `LOW_POWER`, recuperación BT 1-toque / reset stack BT y límite horizontal invisible en títulos largos |
| `v1.1.12` | `25` | `52d2db3` | Submenú desplegable limpio `•••` en Música para USB, Canal BT y Reiniciar BT |
| `v1.1.13` | `26` | `ee4f141` | Pausa segura de BT al cambiar a Radio, eliminación de broadcasts ciegos e Inspector REA profundo de Radio/MCU OEM con visor y export JSON |
| `v1.1.14` | `27` | `df49072` | Controlador nativo `HcnRadioController` (`FMPlugService` AIDL 25/31-tx + RDS + cero daño a presets), filtro de ~60 temas HCN y brillo del botón Play sin recortes |
| `v1.1.15` | `28` | `85879b9` | Corrección 3-capas de auto-zoom pegado en inputs WebView, Radio FM limpia + menú `•••` contextual, y `PhoneTelemetryServer` `:8765` + ícono visual de batería en BT |
| `v1.1.16` | `29` | `89e648e` | Corrección de silencios periódicos BT A2DP (`isBtMediaPlayingNow`, coexistencia BLE/DSP) y Balance/Checkup OBD2 Pre-Viaje completo (`0–100`) |
| `v1.1.17` | `30` | `e2a16c2` | Blindaje de estabilidad: lista blanca OEM en `optimizeSystemRam()`, autorrecuperación WebView OOM (`onRenderProcessGone`), tope LRU `150 MB` en caché de mapas con limpieza selectiva en Ajustes, verificación real en `JoyHardwareOptimizer` y scripts ADB seguros sin `pm disable-user` |
| `v1.1.18` | `31` | `1b2352a` | Pausa inteligente de polling/animaciones en segundo plano y Salvapantallas, toggle reversible **Modo Fluidez AC8227L (`GPU Lite`)** y **Guardián de Alternador y Batería OBD2** en vivo (`<13.0V`, `>15.0V`, `<11.8V` KOEO) |
| `v1.1.19` | `32` | `95b0a6c` | **Historial Automático de Viajes (Trip Log)** offline (máx. 60 trayectos) con costo estimado en **COP**, observador no intrusivo de teclas del timón (`dispatchKeyEvent`) + Mini HUD flotante, arranque en frío con DOM diferido de Ajustes y archivo de prototipos históricos en `archive/` |
| `v1.1.20` | `33` | `25d7ecf` | Horario real de **Pico y Placa** (`7:00 a. m. – 8:00 p. m.` Popayán/estándar y `6:00 a. m. – 9:00 p. m.` Bogotá) con cambio automático en vivo al cruzar inicio/fin de franja |
| `v1.1.21` | `34` | `d02b42c` | Exención offline de los **18 festivos oficiales de Colombia** (fijos + Ley Emiliani + Semana Santa/Pascua) en Pico y Placa + actualización de memoria técnica y 23 suites canónicas |
| `v1.1.22` | `35` | `cacb9d2` | Blindaje anti-secuestro de audio BT/FM en `playAlertChime()` (prohibido `AudioContext` en WebView nativo + tono nativo `STREAM_NOTIFICATION` silenciado con BT/Radio/llamada) y calibración **GM RVC** (`12.5–13.3V` = `RVC Eco` normal, falla real `<12.2V` ≥35 s, cooldown 10 min) en Guardián y Checkup OBD2 |
| `v1.1.23` | `36` | `9491d96` | Eliminación del mini-HUD flotante duplicado de volumen (`#joy-hw-hud`) conservando la sincronización silenciosa de teclas físicas/timón (`onHardwareKeyEvent`) |
| `v1.1.24` | `37` | `10c7089` | **Mapa GPU Turbo AC8227L**: pre-tintado nativo Kotlin con `ColorMatrix` (`RGB_565` + JPEG 86) en `serveCachedMapTile`, eliminación de CSS `filter`/`backdrop-filter` sobre `#view-map`, cuadrícula offline bajo demanda, `zoomSnap: 1` y anti-jitter GPS |
| `v1.1.25` | `38` | `65d5040` | Modal **Chequeo OBD-II** sin etiqueta "Pre-Viaje", corregido el apeñuzcamiento/solapamiento en Chrome 61 (`1024×600`) con flujo de bloque `.obd-ck-body`, `grid-gap` y montaje en `#tablet-viewport` + reconstrucción de **Destino y Ruta · IR A** con últimos trayectos y respaldo solo `Casa` (sin Waze/Maps) |
| `v1.1.26` | `39` | `9c9e535` | Atajo fijo **`🏠 Casa`** en el encabezado de *Destino y Ruta* cuando hay recientes + botones para quitar un reciente individual (`✕`) o limpiar la lista completa desde el buscador del Mapa |
| `v1.1.27` | `40` | Release | Motor nativo multi-fuente de búsqueda cercana (`searchMapPlacesAsync`: ArcGIS local/categorías + Photon bbox + Nominatim local + ArcGIS Colombia) con ranking híbrido adaptativo proximidad/coincidencia, enriquecimiento de ciudad en direcciones colombianas y 6 chips rápidos + reconocimiento de voz nativo Android (`SpeechRecognizer` + `RecognizerIntent` + rescate de parciales en cabina ruidosa + `RECORD_AUDIO`) + barra de progreso musical de Cockpit al 100% de la card |

---

## 4. Suite de Verificación Automatizada (`tests/`)

Ejecutar desde la raíz (`D:\J Fernando\Yo\Proyectos\JoyOS`):

```powershell
node tests/run_all.mjs
```

Cubre 27 suites canónicas: compatibilidad CSS/JS Chrome 61, espejo byte-a-byte HTML↔assets, integridad de puentes `@JavascriptInterface` y callbacks Kotlin→JS, carátulas/conectividad/llamadas HFP, y regresión completa desde `v1.1.4` hasta `v1.1.27`.
