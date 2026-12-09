# SM64 C Expert — Knowledge Base

> Este archivo es la fuente de verdad del agente `sm64-c-expert`.
> **Leer aquí primero** antes de tocar cualquier archivo del proyecto.
> Si un dato aquí contradice lo que ves en el código, actualiza este archivo.
> Escanear el código solo cuando una sección esté marcada `[DESACTUALIZADO]`
> o cuando el usuario pida añadir algo que no esté documentado aquí.

---

## 1. Estructura del Proyecto

```
sm64-RL/
├── src/
│   ├── pc/
│   │   ├── pc_main.c          ← Entry point; argv parsing; globals del bridge
│   │   ├── gfx/
│   │   │   ├── gfx_sdl2.c     ← Usa gSpeedMultiplier para framerate
│   │   │   └── gfx_glx.c      ← Usa gSpeedMultiplier para framerate
│   │   ├── configfile.c/.h    ← Persistencia de configuración del usuario
│   │   └── controller/        ← Input de controlador/teclado
│   ├── game/
│   │   ├── game_init.c/.h     ← Inicialización del loop principal
│   │   ├── level_update.c/.h  ← Lógica de actualización de niveles
│   │   └── ...
│   └── menu/
│       └── title_screen.c     ← Lee gAutoStartLevelNum para saltar menú
├── java/
│   ├── GameLauncher.java      ← Construye el ProcessBuilder con los args
│   └── LevelSelector.java     ← UI JavaFX principal (ComboBox + Spinner)
├── include/
│   └── sm64.h                 ← Tipos globales: s8, s16, s32, f32, u8...
└── Makefile                   ← Build system; VERSION=us; salida: build/us_pc/sm64.us
```

---

## 2. El Bridge C↔Java

### Flujo completo

```
LevelSelector.java  (JavaFX UI)
  │  usuario elige nivel + velocidad + [futuros params]
  ▼
GameLauncher.java  .launch(courseId, speed)
  │  ProcessBuilder: binary --level <num> --speed <float>
  ▼
build/us_pc/sm64.us  (binario nativo)
  │
  ▼
src/pc/pc_main.c  main()  ← argv parsing
  │  escribe globals en memoria
  ▼
game loop / level loader / RL hooks
```

### Globals activos hoy

| Global | Tipo | Declarado en | Usado en | Valor por defecto |
|--------|------|-------------|----------|-------------------|
| `gAutoStartLevelNum` | `s8` | `pc_main.c:46` | `title_screen.c:92,165` | `0` (no saltar) |
| `gAutoStartActNum` | `s8` | `pc_main.c:47` | `title_screen.c:94` (→ `gCurrActNum`) | `1` |
| `gSpeedMultiplier` | `float` | `pc_main.c:48` | `gfx_sdl2.c:275`, `gfx_glx.c:455` | `1.0f` |
| `gDebugLevelSelect` | `s8` | `pc_main.c:43` | activado al parsear `--level` | `0` |

### Args CLI activos hoy

```c
// src/pc/pc_main.c, línea ~238
if (strcmp(argv[i], "--level") == 0 && i + 1 < argc) {
    gAutoStartLevelNum = (s8)atoi(argv[++i]);
    gDebugLevelSelect = 1;
} else if (strcmp(argv[i], "--star") == 0 && i + 1 < argc) {
    gAutoStartActNum = (s8)atoi(argv[++i]);
    if (gAutoStartActNum < 1) gAutoStartActNum = 1;
    if (gAutoStartActNum > 6) gAutoStartActNum = 6;
} else if (strcmp(argv[i], "--speed") == 0 && i + 1 < argc) {
    gSpeedMultiplier = (float)atof(argv[++i]);
    if (gSpeedMultiplier < 1.0f) gSpeedMultiplier = 1.0f;
    if (gSpeedMultiplier > 100.0f) gSpeedMultiplier = 100.0f;
}
```

| Arg CLI | Tipo | Global destino | Rango / clamp |
|---------|------|----------------|---------------|
| `--level <n>` | `s8` | `gAutoStartLevelNum` (+ `gDebugLevelSelect = 1`) | sin clamp |
| `--star <n>` | `s8` | `gAutoStartActNum` → `gCurrActNum` | clamp 1–6 |
| `--speed <f>` | `float` | `gSpeedMultiplier` | clamp 1.0–100.0 |
| `--no-render` | flag | `gNoRender = 1` | backend gráfico dummy |
| `--no-music` | flag | `gNoMusic = 1` | silencia música + jingles (ver §12) |
| `--enemy TYPE,IDX,X,Z` | lista | `gEnemyOverrides[]` / `gEnemyOverrideCount` | repetible, ≤ 32; X/Z clamp ±32767; **Y siempre auto-floor** (ver §13) |
| `--hold-until-decidable` | flag | `gRLHoldUntilDecidable = 1` | frame skip; **requiere `--state-sync`**, default OFF (ver §12 del fichero rl-state) |
| `--max-hold <n>` | `uint32_t` | `gRLMaxHold` | default **12**, clamp 1–600 no fatal; sin el flag anterior no hace nada |
| `--air-hold <n>` | `uint32_t` | `gRLAirHold` | **hueco de decisión en el aire**: publica cada n frames de vuelo (dive / ground pound). Default **4**, clamp 0–600 no fatal, **0 = desactivado**; sin `--hold-until-decidable` no hace nada (ver §12.11 del fichero rl-state) |

### `--speed` y el throughput

El binario acepta **1.0–100.0×** (clamp en `src/pc/pc_main.c:276`). La UI ya no
limita a 5.0×: al eliminarse el modo Manual, el slider desapareció y la velocidad
se elige con un `Spinner` editable de **1 a 100** en `java/LevelSelector.java`.

`--speed` es un **limitador por sueño, no un acelerador**: `src/pc/gfx/gfx_dummy.c:80-93`
calcula el presupuesto de frame como `1/(30 × spd)` y duerme lo que sobra; si el frame
ya tardó más que ese presupuesto, no duerme nada y sigue. Consecuencia: pedir más
velocidad de la que la CPU puede dar **no rompe nada, solo degrada**.

**El throughput escala de verdad con este flag** (medido headless, `--no-render`):

| `--speed` | FPS aprox. |
|-----------|-----------|
| `1.0` | ~30 fps |
| `10.0` | ~300 fps |

Con varias instancias, cada una es un proceso aparte que compite por CPU. El tope de
instancias de la UI es `max(1, cores - 1)`, dejando un núcleo al proceso Python del
runner y al sistema.

### Correspondencia Java

**Java ya no lanza el binario del juego.** Lanza el runner de Python, y Python es dueño
de las N instancias (ver §9.10 en `sm64-c-expert-rl-state.md`). La ruta del binario viaja como un argumento más:

```java
// java/GameLauncher.java — buildTrainingCommand(TrainingConfig)
args.add(findPython());               // .venv/bin/python3 si existe, si no "python3"
args.add("-u"); args.add("-m"); args.add("gymnasium_env.runner");
args.add("--binary");  args.add(binaryPath);
args.add("--level");   args.add(cfg.courseId());
args.add("--star");    args.add(String.valueOf(cfg.starId()));
args.add("--speed");   args.add(String.format(java.util.Locale.ROOT, "%.1f", cfg.speed()));
args.add("--instances"); args.add(String.valueOf(cfg.instances()));
// ... --env --shm-prefix --episodes --max-steps --algo --mode [--render]
```

`Locale.ROOT` no es decorativo: sin él, una JVM en locale español emite `--speed 2,5`,
y el `atof()` del lado C lo interpreta como `2.0` sin dar ningún error.

Los métodos `GameLauncher.launch(...)` y `showError(...)`, que lanzaban el binario
directamente en el desaparecido modo Manual, **ya no existen**.

### Flujo del acto (estrella)

`main()` parsea `--star` → `gAutoStartActNum` → `intro_regular()` devuelve `101`
(pantalla de level select de debug) → `intro_level_select()` detecta
`gAutoStartLevelNum > 0` y asigna `gCurrSaveFileNum = 1`,
`gCurrActNum = gAutoStartActNum`, desbloquea todas las caps con
`save_file_set_flags(SAVE_FLAG_HAVE_WING_CAP | SAVE_FLAG_HAVE_METAL_CAP | SAVE_FLAG_HAVE_VANISH_CAP)`,
y devuelve `gCurrLevelNum`.
`gCurrActNum` es `s16`, declarado en `src/game/area.c:33`, `extern` en
`src/game/area.h:145`.
Las caps se desbloquean **siempre** en todo auto-arranque (no hay flag CLI para esto).

---

## 3. Niveles registrados en la UI

```java
// java/LevelSelector.java, línea ~31
private static final Level[] LEVELS = {
    new Level("Bob-omb Battlefield", "Course 1", "9", new Star[] {
        new Star("Big Bob-omb on the Summit",      1),
        new Star("Footrace with Koopa the Quick",  2),
        new Star("Shoot to the Island in the Sky", 3),
        new Star("Find the 8 Red Coins",           4),
        new Star("Mario Wings to the Sky",         5),
        new Star("Behind Chain Chomp's Gate",      6)
    })
};
```

El `courseId` (tercer campo del Level) es el número que se pasa como `--level`.
Corresponde a `gCurrLevelNum` internamente (`src/menu/title_screen.c`).
El `Star.id` se pasa como `--star` y corresponde a `gCurrActNum`.
Nombres de estrellas extraídos de `text/us/courses.h` (fuente oficial).

---

## 4. Tipos C del Codebase

| Alias | Tipo real | Tamaño |
|-------|-----------|--------|
| `s8`  | `signed char` | 8 bit |
| `s16` | `short` | 16 bit |
| `s32` | `int` | 32 bit |
| `f32` | `float` | 32 bit |
| `u8`  | `unsigned char` | 8 bit |
| `u16` | `unsigned short` | 16 bit |
| `u32` | `unsigned int` | 32 bit |

Definidos en `include/sm64.h` via los includes de `include/ultra64/types.h`.

---

## 5. Build System

| Campo | Valor |
|-------|-------|
| Comando canónico | `make version=us` |
| Paralelo | `make -j$(nproc) version=us` |
| Binario de salida | `build/us_pc/sm64.us` |
| Directorio de trabajo | raíz del proyecto `/home/reyrata/sm64-RL` |
| VERSION por defecto | `us` |
| Target Linux | `EXE = $(BUILD_DIR)/$(TARGET)` |
| Makefile principal | `Makefile` (incluye `util.mk`, `Makefile.split`) |

**Nota:** Cambios en `.h` requieren make completo (no incremental).

---

## 6. Patrón para Añadir un Nuevo Parámetro

Cuando el usuario pida exponer un nuevo parámetro C a Java, seguir este checklist exacto:

1. **`src/pc/pc_main.c`** — Declarar el global cerca de la línea 44:
   ```c
   <tipo> gNuevoParam = <default>;
   ```
2. **`src/pc/pc_main.c` `main()`** — Añadir bloque de parsing (línea ~244):
   ```c
   } else if (strcmp(argv[i], "--nuevo-param") == 0 && i + 1 < argc) {
       gNuevoParam = (<tipo>)atoi(argv[++i]);   // o atof si es float
   }
   ```
3. **Header relevante** — Si otro `.c` necesita el global, añadir:
   ```c
   extern <tipo> gNuevoParam;
   ```
4. **`java/GameLauncher.java`** — Añadir al `ProcessBuilder`:
   ```java
   "--nuevo-param", String.valueOf(nuevoParam),
   ```
5. **`java/LevelSelector.java`** — Exponer el control en la UI y pasarlo a `launch()`.
6. **Actualizar este archivo** — Sección "Globals activos" y "Args CLI activos".
7. **Compilar:** `make version=us`

---

## 7. Cuándo Sí Escanear

Escanear código **sólo en estos casos** (y preguntar antes):

- El usuario pide una feature que involucra un archivo no listado aquí.
- Hay un error de compilación con un símbolo desconocido.
- El usuario dice que el código fue refactorizado y este doc puede estar desactualizado.
- Se necesita trazar cómo un global llega a un subsistema nuevo (audio, cámara, etc.).

Scripts disponibles en `.claude/scripts/`:
- `scan_bridge.sh` — Audita el estado actual del bridge completo
- `scan_args.sh` — Lista args CLI con contexto de código
- `scan_symbol.sh <nombre>` — Busca un símbolo en src/ e include/
- `scan_feature.sh <keyword>` — Archivos que mencionan una feature
- `scan_makefile.sh` — Variables y targets del Makefile
- `probe_frame_skip.py` — **lanza el juego** headless y sondea el frame skip
  (`framesHeld`, `publishReason`, invariante `Δframe == framesHeld`). Ver §12.9
  del fichero rl-state. Uso: `.venv/bin/python3 .claude/scripts/probe_frame_skip.py --max-hold 60`
  Patrón `--input dive` (+ `--air-hold`, `--run-tics`) para sondear el hueco de
  decisión aéreo: §12.11 del fichero rl-state. Patrones `fwd-jump-alt` / `pole` y la
  **guarda de cordura del spawn** (`--expect-y`, aborta con código 3 si el spawn es
  malo) + `--show-xz`: §12.12 del fichero rl-state. **Regla dura de los sondeos:
  siempre `--level 9` y NUNCA `--spawn-y`** (auto-floor con `find_floor()`)

---

## 8. Historial de Cambios

| Fecha | Cambio | Archivos afectados |
|-------|--------|--------------------|
| 2026-11-03 | Creación del doc con estado inicial | — |
| 2026-11-03 | Añadido arg `--star` + global `gAutoStartActNum` (→ `gCurrActNum`) | `src/pc/pc_main.c`, `src/menu/title_screen.c` |
| 2026-11-25 | Documentado el subsistema `rl_state` (bridge C↔Python) → §9 | `src/pc/rl_state.c/.h`, `src/pc/pc_main.c`, `src/pc/controller/controller_rl.c`, `src/pc/controller/controller_entry_point.c` |
| 2026-11-25 | Corregido clamp de `--speed` en §2 (era 1.0–5.0, el real es 1.0–100.0) + anotado el límite de 5.0× del slider de la UI y el throughput medido | doc only (`pc_main.c:276`, `LevelSelector.java:298`) |
| 2026-11-26 | Sistema de enemigos en la shm: `struct RLEnemy` + 16 slots ordenados por distancia, `RL_STATE_VERSION 2→3`, `SHM_FMT` actualizado → ver §10 en `sm64-c-expert-rl-state.md` | `src/pc/rl_state.h`, `src/pc/rl_state.c`, `gymnasium_env/envs/sm64_connection.py` |
| 2026-11-25 | Eliminado el modo Manual de la UI: §2 reescrita (Java ya no lanza el binario, lanza el runner de Python; velocidad por Spinner 1–100; `GameLauncher.launch`/`showError` borrados) | doc only (`LevelSelector.java`, `GameLauncher.java`) |
| 2026-11-26 | Añadido flag `--no-music` + global `gNoMusic` (silencia música de nivel y jingles, mantiene SFX) → ver §12 | `src/pc/no_music.h` (nuevo), `src/pc/pc_main.c`, `src/audio/external.c` |
| 2026-11-26 | Añadido flag repetible `--enemy TYPE,IDX,X,Y,Z` (override de posición de enemigos de BoB) → ver §13 | `src/pc/enemy_override.h` + `.c` (nuevos), `src/pc/pc_main.c`, `src/game/macro_special_objects.c`, `src/game/object_list_processor.c` |
| 2026-12-09 | **Frame skip paso 1** — bump de ABI `RL_STATE_VERSION 3→4` con la feature **APAGADA**: campos `framesHeld`/`publishReason`/`healthMin` (tras `enemies[]`, antes de `actionBits`) + bitmask `RL_PUB_*`; `sizeof` 548→560, `offsetof(actionBits)` 544→556, `offsetof(enemies)` sin mover (96). Lado Python en el mismo commit (`SHM_VERSION = 4`, `SHM_FMT` con `'IIi'`, `_FIELDS`, assert 560, constantes `PUB_*`) → ver §9.6.1 en `sm64-c-expert-rl-state.md` | `src/pc/rl_state.h`, `src/pc/rl_state.c`, `gymnasium_env/envs/sm64_connection.py` |
| 2026-12-09 | **Frame skip paso 2** — `rl_state_tick()` (nuevo hook del frame, sustituye a `rl_state_publish()`), `rl_hold_reason()`, acumulador de `healthMin`, helpers factorizados `rl_in_level()`/`rl_is_dead()`/`rl_is_star()`, flags `--hold-until-decidable` + `--max-hold` (default 12). **Opt-in: sin flags el comportamiento es idéntico al anterior.** Agua fuera de los decidibles por decisión explícita → ver §12 en `sm64-c-expert-rl-state.md` | `src/pc/rl_state.h`, `src/pc/rl_state.c`, `src/pc/pc_main.c`, `gymnasium_env/envs/sm64_connection.py`, `gymnasium_env/runner.py` |
| 2026-12-09 | Sondeo empírico del frame skip (`.claude/scripts/probe_frame_skip.py`, nuevo): salto/`maxHold`/invariante + casos límite (poste, muerte, `--spawn-y` sin suelo) → §12.9 y §12.10 en `sm64-c-expert-rl-state.md`. Corregido §13: el formato real de `--enemy` es `TYPE,IDX,X,Z` (4 campos, Y siempre auto-floor), no 5 | `.claude/scripts/probe_frame_skip.py` (nuevo), doc only |
| 2026-12-09 | **Frame skip paso 4 — casos límite sondeados en BoB** (muerte por Chain Chomp cortando el hold a 15 de 60 frames, `ACT_HOLDING_POLE` saliendo por `MAXHOLD` con `framesHeld == 30`, `--air-hold 0` y `--air-hold > --max-hold`), repetidos con render. Guarda de cordura del spawn + patrones `fwd-jump-alt`/`pole` + `--show-xz` en el script. Documentada la regla dura **siempre `--level 9`, nunca `--spawn-y`** y corregido el dato falso de "la vida se regenera estando quieto" → §12.12 en `sm64-c-expert-rl-state.md` | `.claude/scripts/probe_frame_skip.py`, doc only |
| 2026-12-09 | **Frame skip paso 3 — hueco de decisión en el aire**: flag `--air-hold N` (default **4**) + global `gRLAirHold` + bit `RL_PUB_AIR_GAP` (1u << 6) / `PUB_AIR_GAP`. **Sin bump de ABI** (`publishReason` ya era `uint32_t`, `sizeof` sigue 560, `RL_STATE_VERSION` sigue 4). Resuelve que el agente no pudiera hacer dive/ground pound/patada aérea porque nunca recibía un tic con `ACT_FLAG_AIR`. **Dive verificado en caliente en BoB** (`ACT_DIVE 0x0188088A` alcanzado desde un tic `AIR_GAP`) → §12.11 en `sm64-c-expert-rl-state.md` | `src/pc/rl_state.h`, `src/pc/rl_state.c`, `src/pc/pc_main.c`, `gymnasium_env/envs/sm64_connection.py`, `gymnasium_env/runner.py`, `.claude/scripts/probe_frame_skip.py` |
| 2026-12-09 | Fix off-by-one de `MAXHOLD`: `sFramesHeld + 1 >= gRLMaxHold` → `sFramesHeld >= gRLMaxHold` (el tope efectivo era `N-1`). Precondición de `rl_hold_reason()` documentada en `.c` y `.h` → §12.3 en `sm64-c-expert-rl-state.md` | `src/pc/rl_state.c`, `src/pc/rl_state.h` |

---

## 9. El Subsistema `rl_state` (Bridge C↔Python)

> Movido a su propio fichero: **lee `.claude/sm64-c-expert-rl-state.md`**
> antes de tocar `rl_state.*`, `controller_rl.c`, los flags
> `--state-shm`/`--state-sync`, o el lado Python del bridge. No hace falta
> cargarlo para tareas normales de niveles, args CLI o build (§1-§8).

---

## 12. Audio desactivado para RL (`--no-music`)

**Decisión: Opción A (flag CLI opt-in).** El juego sigue sonando normal para humanos;
el RL añade `--no-music` y se queda sin música.

| Pieza | Dónde |
|-------|-------|
| Global `s8 gNoMusic = 0` | `src/pc/pc_main.c` (junto a `gNoRender`) |
| Parsing `--no-music` | `src/pc/pc_main.c`, cadena `else if` de `main()` (tras `--no-render`) |
| `extern` + doc del contrato | `src/pc/no_music.h` (nuevo, patrón de `spawn_override.h`) |
| Hook | `src/audio/external.c`, `seq_player_play_sequence()` |

**Por qué ese hook:** `seq_player_play_sequence()` (static, `external.c`) es el **único**
chokepoint por el que arrancan todas las secuencias del juego; el argumento `player`
las separa: `SEQ_PLAYER_LEVEL` (0) música de fondo, `SEQ_PLAYER_ENV` (1) jingles
(estrella, puzzle, carrera, Peach, Koopa…), `SEQ_PLAYER_SFX` (2) el reproductor de
efectos. Toda la API pública (`play_music`, `play_star_fanfare`, `play_course_clear`,
`play_power_star_jingle`…) desemboca ahí. Un único `if` cubre música + jingles sin
tocar los SFX:

```c
if (gNoMusic && player != SEQ_PLAYER_SFX) {
    return;
}
```

**Posición exacta del `return`:** después del bloque de contabilidad
(`sCurrentBackgroundMusicSeqId`, `sBackgroundMusicForDynamics`, `sMusicDynamicDelay`
y el reset de `D_80360928[player][i].remainingFrames`) y antes del
`load_sequence()` / arranque real. Así `get_current_background_music()`, la cola
`sBackgroundMusicQueue` y `process_level_music_dynamics()` mantienen el mismo estado
que el juego original — solo no suena nada. Importa porque
`src/game/level_update.c:445,585-611` decide con `get_current_background_music()` si
reinicia la música al cambiar de área (son comparaciones por frame, sin bucles de
espera: no hay riesgo de soft-lock).

**No se usó Opción B** (volumen 0 / mute global) porque `set_audio_muted()` silencia
también los SFX y se resetea en varios puntos del juego (pausa, `sound_reset`),
así que no es un off estable.

**No afecta al ABI de `rl_state`.** Es input por CLI, igual que `--spawn-*`.
Falta (si se quiere): propagarlo desde `gymnasium_env/runner.py` y la UI JavaFX.

---

## 13. Override de posición de enemigos (`--enemy`)

> Añadido 2026-11-26. Permite reubicar enemigos concretos del área para currículo
> de RL (acercar/alejar amenazas sin tocar la física ni el nivel original).
> **NO afecta al ABI de `rl_state`**: no hay campo nuevo en la shm ni cambia `SHM_FMT`.
> Es input por CLI, igual que `--spawn-*` (§11 del fichero rl-state). (La versión del
> ABI es hoy la `4`, pero no por esto: la subió el bloque de metadatos del hold,
> §9.6.1 del fichero rl-state.)

### 13.1 Flag CLI

```
--enemy TYPE,IDX,X,Z          (repetible, hasta ENEMY_OVERRIDE_MAX = 32)
```

> **CORREGIDO 2026-12-09:** el formato real son **4 campos**, no 5. La Y no se pasa:
> es **siempre** auto-floor (`ov->hasY = 0` fijo en `enemy_override_parse()`,
> `pc_main.c:159`). Esta sección documentaba `TYPE,IDX,X,Y,Z` y estaba desactualizada.
> **Trampa:** un spec de 5 campos **no da error** — el bucle de `strtok` corta en
> `n < 4`, así que `--enemy bobomb,0,-6300,auto,6464` se parsea como `X=-6300`,
> `Z=atof("auto")=0` y el enemigo acaba en Z=0 sin que nada avise. Verificado en caliente.

| Campo | Valores | Notas |
|-------|---------|-------|
| `TYPE` | `goomba` · `spawner` · `bobomb` · `bobomb_still` · `koopa` | nombres en `sEnemyKindNames[]`, `enemy_override.c` |
| `IDX` | `s16` ≥ 0 | índice **dentro de su tipo**, 0-based |
| `X`, `Z` | float | clamp a ±32767 con warning (destino es `s16`) |
| `Y` | — | no se pasa: siempre `find_floor(x, 20000, z) + 1` |

Ejemplos:
```bash
./build/us_pc/sm64.us --level 9 --star 1 --enemy goomba,0,0,0
./build/us_pc/sm64.us --level 9 --star 2 --enemy koopa,0,0,0 --enemy bobomb,5,1500,2000
```

El parse (`enemy_override_parse()` en `src/pc/pc_main.c`) usa `strtok` sobre una copia
en `char buf[128]`, no sobre `argv` (strtok es destructivo). **`strcmp(field, "auto")`
se evalúa ANTES de `atof`**, porque `atof("auto")` devuelve `0.0` silenciosamente y
dejaría enemigos a Y=0 sin que nada pareciese roto.

Todo error es **no fatal**: avisa por `stderr` y el juego sigue. Casos cubiertos:
tipo desconocido, campos ausentes (`n != 5`), índice negativo, override duplicado
para el mismo `(kind, idx)` (gana el primero), y tabla llena.

### 13.2 Tipos (`enum EnemyKind`) y numeración

| Kind | Preset / origen | Behavior | Cantidad en BoB área 1 |
|------|-----------------|----------|------------------------|
| `EK_GOOMBA` | `macro_goomba` | `bhvGoomba` | 2 |
| `EK_SPAWNER` | `macro_goomba_triplet_spawner` | `bhvGoombaTripletSpawner` | 3 |
| `EK_BOBOMB` | `macro_bobomb` | `bhvBobomb` | 11 |
| `EK_BOBOMB_STILL` | `macro_bobomb_still` | `bhvBobomb` (bp2 = 1) | 1 |
| `EK_KOOPA` | spawn info del level script | `bhvKoopa` | 1 (KtQ en acto 2, normal en 3–6) |

**La numeración es por tipo y por orden de aparición en la lista del área**, NO el orden
por distancia de `rl_state` (§10.3 del fichero rl-state). Para BoB área 1 el orden sale
de `levels/bob/areas/1/macro.inc.c` y se puede volcar con:

```bash
python3 -I .claude/scripts/resolve_macro_presets.py bob 1
```

`macro_koopa` / `macro_koopa_shellless` devuelven **−1** en
`enemy_override_kind_from_preset()` a propósito: el koopa de BoB no es un macro object,
viene de un `OBJECT_WITH_ACTS` del level script y se cuenta en el otro hook. Si los dos
hooks contaran koopas, los índices se solaparían.

`EK_SPAWNER` mueve el spawner invisible, así que la tripleta de goombas nace en la
posición nueva (verificado: tres goombas extra alrededor de la coordenada pedida ~240
frames después de cargar).

### 13.3 Los dos hooks

| Kinds | Fichero / función | Qué se parchea |
|-------|-------------------|----------------|
| goomba, spawner, bobomb, bobomb_still | `src/game/macro_special_objects.c`, `spawn_macro_objects()` | el array local `macroObject[MACRO_OBJ_X/Y/Z]`, tras resolver el preset y **antes** de `spawn_object_abs_with_rot()` |
| koopa | `src/game/object_list_processor.c`, `spawn_objects_from_info()` | `spawnInfo->startPos[0..2]`, tras `segmented_to_virtual(spawnInfo->behaviorScript)` y **antes** de que se copie a `oPosX/Y/Z` |

Detalles que importan:

- **`oHome` se deriva de `oPos`**, no de la spawn info: lo hace `bhv_cmd_set_home`
  (`src/engine/behavior_script.c:744-746`) en el primer update del behavior. Por eso
  basta con parchear la posición de spawn; el "home" al que vuelven goombas y bob-ombs
  sigue al override sin tocar nada más.
- **`find_floor` ya funciona en ambos hooks.** Las superficies estáticas se cargan antes:
  `load_area_terrain()` (`src/engine/surface_load.c:670-679`) llama a `spawn_macro_objects()`
  al final, y `load_area()` (`src/game/area.c:234-241`) llama a `spawn_objects_from_info()`
  después de `load_area_terrain()`.
- **El filtro del koopa** compara `script == segmented_to_virtual(bhvKoopa)`, no
  `spawnInfo->behaviorScript == bhvKoopa`: `script` ya viene traducido unas líneas antes.
- Se parchea la **posición, no el preset**: los `oBehParams`, la rotación Y y el
  `respawnInfo` del macro object siguen intactos, así que el enemigo se comporta igual.
- Todo el bloque va guardado por `if (gEnemyOverrideCount > 0)`: sin flags `--enemy`
  el coste es una comparación por objeto y el comportamiento es bit a bit el viejo.

### 13.4 Contadores: locales, no estáticos

Deliberadamente **locales a la llamada**, no `static`:

- `s16 typeCount[EK_COUNT]` en `spawn_macro_objects()` — se llama una vez por carga
  de área.
- `s16 koopaIdx` en `spawn_objects_from_info()` — idem, y va fuera del `while` por si
  un área tiene varias spawn infos con `bhvKoopa`.

Con `static` los índices se desplazarían en cada recarga de área y el mismo comando daría
resultados distintos entre episodios. Al ser locales, la numeración es estable y el
proceso de larga vida (que no se relanza entre episodios, §9.10 del fichero rl-state)
reaplica el mismo override en cada carga.

### 13.5 Fallback de `auto` y avisos

```
if hasY:                       y = ov->y                      (sin validar que haya suelo)
else:  find_floor(x,20000,z)   floor != NULL -> y = floorY + 1
                               floor == NULL -> NO se parchea nada (el enemigo
                                                se queda en su posición original)
```

Con `Y` explícita **no hay red de seguridad**: si no hay geometría debajo, el enemigo cae
indefinidamente (verificado: `goomba,0,30000,3000,30000` → `pos = (30000, −11004, 30000)`).
Con `auto` y sin suelo se avisa y no se mueve. Misma política que `--spawn-y` (§11.4).

Avisos a `stderr` (`printf` está stubbeado en `pc_main.c`, ver §11.6 del fichero rl-state):

| Mensaje | Cuándo |
|---------|--------|
| `[enemy] override <kind>/<idx> -> (x, auto-floor\|explicita, z)` | al parsear, confirmación |
| `[enemy] tipo desconocido '<s>' (validos: …)` | `TYPE` no reconocido |
| `[enemy] '<spec>' no tiene el formato TYPE,IDX,X,Y,Z` | campos != 5 |
| `[enemy] <kind>/<idx> sin suelo en (x, z): no se mueve` | `auto` + `find_floor` NULL |
| `[enemy] <kind>/<idx> no existe en el area <n> (hay <m>)` | índice fuera de rango (tras el bucle de macro objects) |
| `[enemy] koopa/<idx> no existe aqui (hay <m>)` | idem para koopa; solo si esa llamada traía algún koopa (`spawn_objects_from_info` también se llama con `gMarioSpawnInfo`, donde el aviso sería falso positivo) |

### 13.6 Resultados verificados (headless, BoB, `--speed 20`, lectura al cargar nivel)

| Caso | Resultado |
|------|-----------|
| `--enemy goomba,0,0,auto,0` | goomba en `(0, 364, 0)`; ya no hay goomba en `(−2713, 152, 5778)` |
| sin `--enemy` | goombas en `(−2713,152,5778)` y `(−342,432,5433)` — comportamiento viejo intacto |
| `--enemy bobomb,5,1500,auto,2000` | bob-omb en `(1500, 768, 2000)`; el de `(6888,2003,−5608)` desaparece |
| `--enemy koopa,0,0,auto,0 --star 2` | Koopa the Quick (`type=3`) en `(0, 364, 0)` |
| `--enemy bobomb_still,0,0,auto,0` | bob-omb en `(0, 364, 0)`; el de `(1127,2898,−2495)` desaparece |
| `--enemy spawner,0,-2400,auto,5600` | 3 goombas extra alrededor de `(−2400, 5600)` tras ~240 frames |
| `--enemy goomba,99,0,auto,0` | aviso "no existe en el area 1 (hay 2)", nada se mueve, no crashea |
| `--enemy wario,0,0,auto,0` | aviso "tipo desconocido", no crashea |
| `--enemy goomba,0,30000,auto,30000` | aviso "sin suelo", el goomba se queda en su sitio |
| `--enemy goomba,0,30000,3000,30000` (Y explícita) | se mueve y cae sin fin: `(30000, −11004, 30000)` |

### 13.7 Pendiente

- El lado Java/Python **no pasa todavía** `--enemy`: hay que añadirlo a `extra_args` de
  `SM64Connection`, a la CLI de `gymnasium_env.runner` y a `java/GameLauncher.java`.
- Solo cubre los enemigos de BoB área 1. Chain Chomp (`macro_chain_chomp`) y King Bob-omb
  (spawn info con `bhvKingBobomb`) **no** tienen kind: añadirlos es una línea en
  `enemy_override_kind_from_preset()` / en el hook de spawn infos.
- No hay forma de **borrar** un enemigo, solo de moverlo.

