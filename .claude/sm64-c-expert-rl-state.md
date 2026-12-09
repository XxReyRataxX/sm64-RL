> Fichero separado de `sm64-c-expert-config.md` porque documenta un subsistema
> aparte (el puente IPC con Python: shm POSIX, semaforos, ABI, banderas
> derivadas) que no hace falta cargar para tareas normales de niveles, args CLI
> o build. **Leer esto en vez del fichero principal** cuando la tarea toque
> `src/pc/rl_state.*`, `src/pc/controller/controller_rl.c`, los flags
> `--state-shm`/`--state-sync`, o el lado Python del bridge
> (`gymnasium_env/envs/sm64_connection.py`, `gymnasium_env/runner.py`).

---

# El Subsistema `rl_state` (Bridge C↔Python)

> Pieza central del TFG: exporta `gMarioState` a memoria compartida POSIX y recibe
> de vuelta la acción del agente. Archivos: `src/pc/rl_state.h`, `src/pc/rl_state.c`,
> hook en `src/pc/pc_main.c`, backend de input en
> `src/pc/controller/controller_rl.c` (+ registro en `controller_entry_point.c`).

### 9.1 Args CLI que parsea `main()` (`src/pc/pc_main.c:264-287`)

| Arg CLI | Destino | Tipo | Notas |
|---------|---------|------|-------|
| `--state-shm <name>` | `sRLShmName` (`static const char *`, `pc_main.c:55`) | — | **No es un global**: es file-scope static. Activa todo el subsistema |
| `--state-sync` | `sRLSyncMode` (`static int`, `pc_main.c:56`) | — | Modo semáforos (handshake bloqueante) |
| `--no-render` | `gNoRender` | `s8` | Headless: fuerza `gfx_dummy_renderer_api` + `gfx_dummy_wm_api` (`pc_main.c:179`) |
| `--level <n>` | `gAutoStartLevelNum` (+ `gDebugLevelSelect = 1`) | `s8` | Ver §2 |
| `--star <n>` | `gAutoStartActNum` | `s8` | clamp 1–6 |
| `--speed <f>` | `gSpeedMultiplier` | `float` | clamp **1.0–100.0**. La UI lo expone con un Spinner 1–100 — ver §2 |
| `--spawn-x/-y/-z/-yaw` | `gSpawnX/Y/Z`, `gSpawnYaw` | `f32`/`s16` | Override del spawn de Mario — ver §11 |

Ninguno de ellos usa getopt: `strcmp` + `atoi`/`atof`, igual que el resto.

### 9.2 Ciclo de vida y hook del frame

```
main()                      → parsea argv
main_func()                 → si sRLShmName != NULL: rl_state_init(sRLShmName, sRLSyncMode)
                              (pc_main.c:236; si falla pone sRLShmName = NULL y el
                               juego sigue corriendo SIN export, no aborta)
while(1) main_loop(produce_one_frame)
produce_one_frame()         → gfx_start_frame / game_loop_one_iteration / audio / gfx_end_frame
                              y AL FINAL: if (sRLShmName != NULL) rl_state_publish();
                              (pc_main.c:113-117)
```

### 9.3 Objetos POSIX y la regla de un `<name>` por instancia

Prefijos como constantes en `rl_state.h`:

| Objeto | Macro | Nombre final |
|--------|-------|--------------|
| Shared memory | `RL_SHM_PREFIX` | `/sm64_state_<name>` |
| Semáforo de estado | `RL_STATE_SEM_PREFIX` | `/sm64_state_<name>` |
| Semáforo de acción | `RL_ACTION_SEM_PREFIX` | `/sm64_action_<name>` |

La shm y el semáforo de estado comparten literal de prefijo pero viven en
namespaces POSIX distintos, así que no colisionan.

**Regla operativa: un `<name>` distinto por instancia.** En modo sync el init hace
`sem_unlink()` de los dos semáforos (barre restos de un run que murió sin limpiar) y
luego `sem_open(O_CREAT | O_EXCL)`. Si otra instancia viva ya usa ese nombre,
`sem_open` devuelve `EEXIST` y **el init falla a propósito** con un mensaje explícito,
en vez de hacer fallback a `O_CREAT` sin `O_EXCL` — que heredaría un contador de
semáforo desconocido y desincronizaría el handshake en silencio. `RL_NAME_MAX = 96`
limita la longitud de las rutas construidas.

### 9.4 El handshake de `--state-sync`

Orden exacto por frame (`rl_state_publish()`):

```
juego: escribe todos los campos en la shm
juego: RL_FENCE()                      // __sync_synchronize(), full fence
juego: sem_post(state)                 // "estado listo"
juego: sem_wait(action)                 ← SE BLOQUEA AQUÍ
Python: sem_wait(state) / lee el struct / decide
Python: escribe actionBits en la shm
Python: sem_post(action)
juego: despierta, RL_FENCE(), decodifica actionBits en gRLButtons/gRLStickX/gRLStickY
juego: avanza el frame siguiente
```

`sem_wait` se reintenta en bucle si devuelve `EINTR`; cualquier otro errno rompe el
bucle con un mensaje a stderr.

**Consecuencia que hay que tener siempre presente: en modo sync el juego solo avanza
cuando recibe una acción.** Cualquier cosa que mantenga la conexión abierta (un test,
un modo "connect" del runner, un episodio pausado) tiene que contestar cada frame o el
proceso del juego se queda congelado indefinidamente dentro de `produce_one_frame()`.

Sin `--state-sync` (solo `--state-shm`), `rl_state_publish()` escribe y hace `return`
tras el fence: no hay semáforos ni protocolo de polling, el juego corre libre.

### 9.5 El contrato de `magic`

`magic` es **la última escritura del init, deliberadamente** (`rl_state.c:200-201`,
con un comentario largo marcado "NO MOVER ESTA LINEA"). El invariante:

> `magic == RL_STATE_MAGIC` es la única señal fiable de que la shm tiene su tamaño
> final (`ftruncate` hecho), está inicializada (`memset` + `version`) y los semáforos
> ya existen.

`shm_open()` crea el objeto con tamaño 0 antes del `ftruncate`, así que publicar
`magic` antes permitiría que Python mapease una shm truncada o esperase semáforos
inexistentes. Si el init falla a mitad, `magic` se queda en 0. En `rl_state_shutdown()`
se pone `magic = 0` antes del `munmap`, porque el mapeo de Python sobrevive al
`shm_unlink`: así Python detecta el cierre en lugar de leer datos rancios.

`RL_STATE_MAGIC = 0x534D3634` (`'S','M','6','4'`).

### 9.6 ABI: `struct RLStateShm`

El layout **es un contrato con Python**, que lo lee con `struct`/`mmap`. Por eso usa
tipos de ancho fijo de `<stdint.h>` y **no** los aliases del codebase (`s8`/`s16`/`f32`).

| Campo | Tipo | Origen |
|-------|------|--------|
| `magic`, `version`, `frame` | `uint32_t` ×3 | constantes + `gGlobalTimer` |
| `pos[3]`, `vel[3]` | `float` | `m->pos`, `m->vel` |
| `forwardVel` | `float` | `m->forwardVel` |
| `faceAngle[3]` | `int32_t` | `m->faceAngle` (s16 promocionado) |
| `action`, `prevAction`, `actionState`, `actionTimer` | `uint32_t` | `gMarioState` |
| `numCoins`, `health` | `int32_t` | `gMarioState` |
| `floorAngle` | `int32_t` | `m->floorAngle` |
| `flags`, `input` | `uint32_t` | `gMarioState` |
| `isDead`, `starCollected`, `inLevel`, `inAir` | `uint8_t` ×4 | derivados (§9.8). Cubren 4 bytes exactos, sin `_pad` |
| `numEnemies` | `uint32_t` | derivado, guardado por `inLevel` (§10) |
| `enemies[16]` | `struct RLEnemy` | derivado, guardado por `inLevel` (§10) |
| `framesHeld` | `uint32_t` | metadato del hold (§9.6.1). **Invariante: siempre ≥ 1** |
| `publishReason` | `uint32_t` | bitmask `RL_PUB_*` (§9.6.1) |
| `healthMin` | `int32_t` | mínimo de `health` visto durante el hold (§9.6.1) |
| `actionBits` | `uint32_t` | **escrito por Python**. Siempre el ÚLTIMO campo |

**Regla dura:** no reordenar ni insertar campos sin subir `RL_STATE_VERSION` (hoy `4`),
y `SHM_FMT` en `gymnasium_env/envs/sm64_connection.py` tiene que cambiar **en el mismo
commit**.

#### 9.6.1 Metadatos del hold (`framesHeld` / `publishReason` / `healthMin`)

> Añadidos en `RL_STATE_VERSION 4` (2026-12-09). Se insertaron **después de `enemies[]`
> y antes de `actionBits`** justamente para no mover `offsetof(enemies) == 96` y
> mantener `offsetof(actionBits) == sizeof - 4`. **Sin `--hold-until-decidable` el
> juego sigue publicando un frame por frame** y estos campos valen `framesHeld = 1`,
> `publishReason = RL_PUB_DISABLED`, `healthMin = health`.

Describen **cuánto avanzó el juego** desde la publicación anterior y **por qué** se
publicó este frame. Valores con el frame skip **apagado** (el default):

| Campo | Rama `m != NULL` | Rama `m == NULL` / fuera de nivel |
|-------|------------------|-----------------------------------|
| `framesHeld` | `1` | `1` |
| `publishReason` | `RL_PUB_DISABLED` | `RL_PUB_DISABLED` |
| `healthMin` | `= health` | `0` (coherente con `health` de esa rama) |

**Invariante del ABI: `framesHeld >= 1` SIEMPRE.** Python puede dividir por él sin
comprobar nada (p.ej. para normalizar recompensa por frame). Nunca vale 0, ni durante
la carga, ni con la feature apagada.

Bitmask `publishReason` (`RL_PUB_*` en `rl_state.h`, espejo `PUB_*` en
`sm64_connection.py`). **Es un bitmask, no un enum**: varias razones pueden darse en el
mismo frame (p.ej. `DEAD | MAXHOLD`).

| Bit | Constante C | Constante Python | Significado |
|-----|-------------|------------------|-------------|
| `1u << 0` | `RL_PUB_DECIDABLE` | `PUB_DECIDABLE` | Mario está en un estado en que decidir importa |
| `1u << 1` | `RL_PUB_DEAD` | `PUB_DEAD` | `isDead` pasó a 1 durante el hold |
| `1u << 2` | `RL_PUB_STAR` | `PUB_STAR` | `starCollected` pasó a 1 durante el hold |
| `1u << 3` | `RL_PUB_NOT_IN_LEVEL` | `PUB_NOT_IN_LEVEL` | `inLevel` pasó a 0 (carga / salida de área) |
| `1u << 4` | `RL_PUB_MAXHOLD` | `PUB_MAXHOLD` | se agotó el límite de frames del hold |
| `1u << 5` | `RL_PUB_DISABLED` | `PUB_DISABLED` | frame skip apagado: se publica cada frame |
| `1u << 6` | `RL_PUB_AIR_GAP` | `PUB_AIR_GAP` | hueco de decision en el aire (`--air-hold N`), §12.11 |

Con el frame skip apagado **solo se emite `RL_PUB_DISABLED`**; los otros seis bits los
pone `rl_hold_reason()` cuando está encendido (§12).

**Añadir un bit nuevo al bitmask NO requiere bump de ABI** (verificado al añadir
`RL_PUB_AIR_GAP` el 2026-12-09): `publishReason` ya es `uint32_t`, los bits altos
estaban libres, el layout del struct no se mueve y `sizeof` sigue siendo 560. Lo único
obligatorio es añadir la constante espejo en `sm64_connection.py` en el mismo commit.
`RL_STATE_VERSION` se queda en **4**.

El frame skip que consume estos campos está implementado: ver **§12**.

`actionBits` se mantiene como último campo **a propósito**: así el lado Python puede
calcular `ACTIONBITS_OFFSET = SHM_SIZE - 4` sin duplicar el formato, y cualquier bloque
de datos nuevo se inserta antes de él. Hay dos guardas de ABI en tiempo de compilación
al principio de `rl_state.c` (`typedef char rl_abi_check_*[... ? 1 : -1]`, truco de array
de tamaño negativo porque el syntax-check del Makefile no garantiza C11) que validan
`sizeof(struct RLEnemy) == 28` y `offsetof(actionBits) == sizeof - 4`. El lado Python
tiene tres `assert` equivalentes.

Datos verificados (2026-12-09, x86-64 Linux, gcc, **versión 4**):

```
sizeof(struct RLEnemy)                     == 28
sizeof(struct RLStateShm)                  == 560
offsetof(struct RLStateShm, isDead)        == 88
offsetof(struct RLStateShm, numEnemies)    == 92
offsetof(struct RLStateShm, enemies)       == 96    (NO se movió al bumpear a 4)
offsetof(struct RLStateShm, framesHeld)    == 544
offsetof(struct RLStateShm, publishReason) == 548
offsetof(struct RLStateShm, healthMin)     == 552
offsetof(struct RLStateShm, actionBits)    == 556   == sizeof - 4  ✓
Python: SHM_FMT = '<IIIfffffffiiiIIIIiiiIIBBBB' + 'I' + 'BBxx3ffiI'*16 + 'IIi' + 'I'
        struct.calcsize(SHM_FMT)   == 560   ✓
        ACTIONBITS_OFFSET          == 556   ✓
        len(_FIELDS)               == 159   ✓ (cuadra con struct.unpack(SHM_FMT))
```

Histórico, por si hay binarios viejos rondando:

| Versión | `sizeof` | `offsetof(actionBits)` | `SHM_FMT` |
|---------|----------|------------------------|-----------|
| 2 | 96 | 92 | `'<IIIfffffffiiiIIIIiiiIIBBBBI'` |
| 3 | 548 | 544 | `'<IIIfffffffiiiIIIIiiiIIBBBB' + 'I' + 'BBxx3ffiI'*16 + 'I'` |

### 9.7 Codificación de `actionBits` y backend de input

```
bits  0..15 : botones N64 crudos (A_BUTTON, B_BUTTON, ... valores CONT_*)
bits 16..23 : stick_x como int8 (-80..80)
bits 24..31 : stick_y como int8 (-80..80)
```

Macros de decodificación en `rl_state.h`: `RL_ACTION_BUTTONS(bits)`,
`RL_ACTION_STICK_X(bits)`, `RL_ACTION_STICK_Y(bits)`.

Globals del subsistema (definidos en `rl_state.c:30-35`, `extern` en `rl_state.h:80-85`):

| Global | Tipo | Significado |
|--------|------|-------------|
| `gRLActive` | `int` | 1 si `rl_state_init()` tuvo éxito |
| `gRLSyncActive` | `int` | 1 si además está en modo `--state-sync` |
| `gRLActionBits` | `uint32_t` | última acción recibida, cruda |
| `gRLButtons` | `uint16_t` | bits 0-15 decodificados |
| `gRLStickX` | `int8_t` | bits 16-23 decodificados |
| `gRLStickY` | `int8_t` | bits 24-31 decodificados |

`controller_rl.c` copia esos globals al `OSContPad` y **sobrescribe, no hace OR**
(`pad->button = gRLButtons`, etc.): la acción del agente es la única fuente de input,
así que un botón no pedido debe quedar a 0. Si `gRLActive == 0` el backend es un
**no-op total** (`return` inmediato), de modo que el teclado y el gamepad siguen
funcionando en modo normal. Su `init()` también es no-op: la shm y los semáforos los
crea `rl_state_init()` desde `pc_main.c` antes del game loop.

Registro en `controller_entry_point.c`: `&controller_rl` es el **primer** elemento de
`controller_implementations[]`, y además `osContGetReadData()` tiene un cortocircuito
explícito — si `gRLActive`, llama solo a `controller_rl.read(pad)` y hace `return`, sin
recorrer el resto del array. Esto es necesario porque los demás backends hacen OR sobre
`pad->button` y podrían inyectar input por encima del agente.

### 9.8 Contrato de las banderas derivadas

```
inLevel = (gCurrLevelNum > 0 && m->action != 0 && m->marioObj != NULL)
isDead        = inLevel && (m->health < 0x100 || actionId ∈ sDeathActions)
starCollected = inLevel && (actionId ∈ sStarActions)
inAir         = inLevel && (m->action & ACT_FLAG_AIR)   // 0x00000800
```
donde `actionId = m->action & 0x1FF` (identificador de acción sin flags).

- **`inLevel` dice si te puedes creer el resto del struct.** Los otros tres van
  **guardados por `inLevel`** y valen 0 fuera del nivel, por construcción.
- Los campos **crudos** (`pos`, `health`, `action`…) son un espejo honesto de
  `gMarioState`: durante la carga valen 0 de verdad, no están "mal".
- Si `gMarioState == NULL`, `rl_state_publish()` solo pone `inLevel = 0` y sale.

**Estado transitorio de carga — no es un caso raro.** En Bob-omb Battlefield el nivel
tarda **~169 frames** en cargar y durante todos ellos Mario no existe:
`health = 0x0000`, `action = 0`, `pos = (0,0,0)`. Sin la guarda de `inLevel`, `isDead`
valía 1 durante esos frames (porque `health < 0x100`) y cualquier entorno que empezase
el episodio ahí lo terminaba en el primer `step()`.

**Dato no obvio, verificado:** de los tres términos de `inLevel`, `gCurrLevelNum > 0`
**no filtra nada en la práctica**. `gCurrLevelNum` se inicializa a `LEVEL_MIN` en
`src/game/area.c:53`, y `LEVEL_MIN = LEVEL_NONE + 1 == 1` en `include/level_table.h:16`;
ninguna asignación del codebase le pone nunca `LEVEL_NONE`. Los términos que gatean de
verdad son `m->action != 0` (con `ACT_UNINITIALIZED == 0`, `include/sm64.h:172`) y
`m->marioObj != NULL`.

Sets de acciones (`rl_state.c:52-60`, comparados contra `actionId`):

```c
sDeathActions[] = { 0x111..0x117,      // death actions
                    0x0C4, 0x0C7,      // drowning / water death
                    0x128, 0x12A, 0x067 };  // death exit variants
sStarActions[]  = { 0x102, 0x103, 0x107, 0x104 };  // star dance / fall after star grab
```

### 9.9 Limpieza (importante: el juego siempre muere por señal)

`rl_state_init()`, solo si tuvo éxito, registra dos cosas:

1. `atexit(rl_state_shutdown)`.
2. Un handler vía `sigaction` para **`SIGTERM` y `SIGINT`** que llama a
   `rl_state_shutdown()` y sale con **`_exit(128 + sig)`** — no `exit()`, que ejecutaría
   los `atexit` desde el contexto de la señal (reentrancia) y no es async-signal-safe.

Esto no es cosmético: el juego acaba en un `while(1) { wm_api->main_loop(...) }` y
**siempre** termina por señal (SIGTERM del launcher, SIGINT de Ctrl+C), y las señales no
ejecutan los `atexit`. Sin el handler, la shm y los dos semáforos quedarían huérfanos en
el kernel **en cada run** (y el siguiente run con el mismo `<name>` chocaría, §9.3).

`rl_state_shutdown()` es **idempotente** (flag `sShutdownDone`), así que es seguro
llamarlo desde el handler y desde `atexit`. Hace: `magic = 0` → fence → `munmap` →
`shm_unlink`; y en modo sync, un **`sem_post(state)` final** para que Python no quede
bloqueado si el juego muere, luego `sem_close` + `sem_unlink` de los dos. El handler se
instala solo en caso de éxito, para no alterar el comportamiento del juego en modo normal.

### 9.10 Contexto de los otros dos lados (orientación)

- **Python** — `gymnasium_env/envs/sm64_connection.py` es **dueño del proceso del juego**:
  lo lanza con `subprocess.Popen([binary, '--state-shm', name, '--state-sync', ...])` y lo
  mata en `close()` (`terminate()` y `kill()` como fallback). `gymnasium_env/runner.py` es
  el punto de entrada (`python -m gymnasium_env.runner`) que invoca el launcher Java.
- **Java** — `java/GameLauncher.java` + `java/LevelSelector.java`. En modo RL **Java no
  lanza nunca el binario del juego**: construye la CLI de `gymnasium_env.runner` (con
  `--binary`, `--level`, `--star`, `--speed`…) y Python es dueño de las instancias.
  Decisión deliberada para que la propiedad del proceso no quede partida en dos.
  (`GameLauncher` conserva además un camino legacy que sí lanza el binario directo, fuera
  del flujo RL.)

---

## §10 Sistema de enemigos

> Añadido en `RL_STATE_VERSION 3` (2026-11-26; el ABI va hoy por la **4**, ver
> §9.6.1 — este bloque no cambió, solo se le añadieron campos detrás). Implementado en
> `src/pc/rl_state.h` (`struct RLEnemy`, `RL_MAX_ENEMIES`, `RL_ENEMY_*`) y
> `src/pc/rl_state.c` (`rl_collect_enemies()`, `rl_enemy_type_of()`).
> El `observation_space` de Gymnasium **todavía no** consume este bloque: el ABI
> ya lo transporta y `SHM_FMT` ya lo parsea, pero el entorno lo ignora.

### 10.1 ABI de `struct RLEnemy`

**28 bytes por slot**, alineación 4. El `_pad[2]` es explícito para que el layout no
dependa del padding que elija el compilador.

| Offset | Campo | Tipo | Significado |
|--------|-------|------|-------------|
| 0 | `type` | `uint8_t` | `RL_ENEMY_*`; `0` ⇒ slot vacío, ignora el resto |
| 1 | `active` | `uint8_t` | `1` si `activeFlags != ACTIVE_FLAG_DEACTIVATED` |
| 2 | `_pad[2]` | `uint8_t` ×2 | relleno |
| 4 | `pos[3]` | `float` ×3 | `oPosX` / `oPosY` / `oPosZ` |
| 16 | `distToMario` | `float` | distancia euclídea 3D a `gMarioState->pos` |
| 20 | `angleToMario` | `int32_t` | `(s16)(atan2s(dz,dx) - m->faceAngle[1])` |
| 24 | `action` | `uint32_t` | `oAction` del objeto (semántica propia de cada behavior) |

Formato Python por slot: **`BBxx3ffiI`** (28 B). En `sm64_connection.py` está en
`ENEMY_FMT`, y los campos se exponen como `e<i>_type`, `e<i>_active`, `e<i>_pos0..2`,
`e<i>_dist`, `e<i>_angle`, `e<i>_action`. Hay un helper `enemy_slots(state)` que
devuelve la lista de dicts ya recortada a `numEnemies`.

### 10.2 Tabla de `type`

| Valor | Constante C | Behavior | Nota |
|-------|-------------|----------|------|
| 0 | `RL_ENEMY_NONE` | — | slot vacío |
| 1 | `RL_ENEMY_GOOMBA` | `bhvGoomba` | |
| 2 | `RL_ENEMY_KOOPA` | `bhvKoopa` | `oBehParams2ndByte` ∈ {0 unshelled, 1 normal, 4 tiny} |
| 3 | `RL_ENEMY_KOOPA_THE_QUICK` | `bhvKoopa` | `oBehParams2ndByte` ∈ {2 BoB, 3 THI} |
| 4 | `RL_ENEMY_CHAIN_CHOMP` | `bhvChainChomp` | |
| 5 | `RL_ENEMY_KING_BOBOMB` | `bhvKingBobomb` | jefe del acto 1 |
| 6 | `RL_ENEMY_BOBOMB` | `bhvBobomb` | bob-omb negro hostil |

### 10.3 Slots: 16 fijos, ordenados por distancia

`RL_MAX_ENEMIES = 16`. El ABI de la shm tiene que tener tamaño constante, así que se
exponen **siempre** 16 slots y los que sobran llevan `type = 0`.

- Los slots están **ordenados por `distToMario` ascendente**: el slot 0 es siempre el
  enemigo más cercano a Mario.
- `numEnemies` = número de slots válidos (≤ 16). **`numEnemies == 16` significa
  "16 o más enemigos presentes"**, no "exactamente 16": solo se exponen los 16 más
  cercanos. BoB llega a los 16 slots con facilidad (11 `macro_bobomb` + 2
  `macro_goomba` + 3 `macro_goomba_triplet_spawner` + chain chomp + jefe).
- `rl_collect_enemies()` hace **inserción ordenada directa sobre un buffer local de 16**,
  no "recolectar todo y ordenar". Motivo: el coste queda acotado por diseño y no hay
  array temporal que pueda desbordarse si un área tiene decenas de enemigos. El
  resultado es idéntico.
- El bloque está **guardado por `inLevel`** igual que `isDead`/`inAir` (§9.8): fuera del
  nivel `numEnemies = 0` y `enemies[]` se pone a cero, en vez de publicar los objetos
  del área anterior a medio descargar.

### 10.4 Cómo se iteran las object lists

Se recorren **solo tres** de las `NUM_OBJ_LISTS` listas (`src/game/object_list_processor.h`):

| Lista | Por qué |
|-------|---------|
| `OBJ_LIST_PUSHABLE` | koopas y bob-ombs empujables |
| `OBJ_LIST_GENACTOR` | goombas, chain chomp, King Bob-omb |
| `OBJ_LIST_DESTRUCTIVE` | bob-ombs que explotan |

Las demás (`LEVEL`, `POLELIKE`, `SURFACE`, `UNIMPORTANT`, `PLAYER`, `SPAWNER`…) no
contienen enemigos de interés; escanearlas sería coste por frame sin información.
Mario vive en `OBJ_LIST_PLAYER`, que no se toca.

Patrón de iteración (lista circular doblemente enlazada con nodo centinela, copiado de
`unload_deactivated_objects_in_list()`):

```c
struct ObjectNode *listHead = &gObjectLists[OBJ_LIST_GENACTOR];
struct ObjectNode *node     = listHead->next;
while (node != NULL && node != listHead) {
    struct Object *obj = (struct Object *) node;
    node = node->next;                 // avanzar ANTES de tocar obj
    if (obj->activeFlags == ACTIVE_FLAG_DEACTIVATED) continue;
    ...
}
```

`ACTIVE_FLAG_DEACTIVATED == 0` (`include/object_constants.h:8`): es un objeto que sigue
en la lista pero ya está muerto, pendiente de que
`unload_deactivated_objects_in_list()` lo saque. Hay que saltarlo o publicarías enemigos
fantasma durante un frame.

`gObjectLists` es `extern struct ObjectNode *gObjectLists` y apunta a `gObjectListArray`;
se comprueba `!= NULL` por si se publica antes de `clear_objects()`.

### 10.5 Filtro por behavior

Se usa **`obj_has_behavior(obj, bhvX)`**, no `obj->behavior == bhvX`. Razón: el campo
`behavior` guarda la dirección ya traducida (`segmented_to_virtual()`), y el helper
aplica la misma traducción antes de comparar. En PC con `NO_SEGMENTED_MEMORY` la
traducción es identidad y el `==` crudo funcionaría, pero el helper es el idioma canónico
del codebase y no se rompe si eso cambia.

**Behaviors incluidos:** `bhvGoomba`, `bhvKoopa`, `bhvChainChomp`, `bhvKingBobomb`,
`bhvBobomb`.

**Behaviors Bob-omb deliberadamente EXCLUIDOS** (existen todos en
`include/behavior_data.h`):

| Behavior | Por qué se excluye |
|----------|--------------------|
| `bhvBobombBuddy` | Bob-omb rosa amistoso (diálogo). No puede dañar a Mario. BoB tiene dos |
| `bhvBobombBuddyOpensCannon` | Variante del anterior en actos 2–6 |
| `bhvBobombAnchorMario` | Sub-objeto invisible del agarre de King Bob-omb, no una entidad |
| `bhvBobombFuseSmoke`, `bhvBobombExplosionBubble`, `bhvBobombExplosionBubble3600`, `bhvBobombBullyDeathSmoke` | Partículas, no enemigos |
| `bhvGoombaTripletSpawner` | Spawner invisible; sus goombas sí se detectan al nacer |

### 10.6 Koopa: el orden de comprobación NO es libre

```c
if (obj->oBehParams2ndByte == KOOPA_BP_TINY)                      -> RL_ENEMY_KOOPA
if (obj->oBehParams2ndByte >= KOOPA_BP_KOOPA_THE_QUICK_BASE)      -> RL_ENEMY_KOOPA_THE_QUICK
else                                                              -> RL_ENEMY_KOOPA
```

Constantes (`include/object_constants.h:576-581`): `UNSHELLED 0`, `NORMAL 1`,
`KOOPA_THE_QUICK_BASE 2` (BoB = 2, THI = 3), **`TINY 4`**.

`KOOPA_BP_TINY` vale **4**, que también cumple `>= 2`. Si se comprobara el rango de
Koopa the Quick primero, el koopa diminuto de THI quedaría clasificado como el NPC de la
carrera. Este es exactamente el mismo orden que usa `bhv_koopa_init()`
(`src/game/behaviors/koopa.inc.c:72-81`), que evalúa `== KOOPA_BP_TINY` antes del rango.

**Koopa the Quick no es hostil**: es el NPC de la carrera del acto 2, no hace daño por
contacto. Se expone como `type` separado (3) justamente para que la política pueda
distinguirlo de un koopa normal y no aprenda a huir de él — o pueda usarlo como
referencia de trazada en la estrella 2.

### 10.7 `distToMario` y `angleToMario` se CALCULAN, no se leen del objeto

**No se usan `oDistanceToMario` ni `oAngleToMario`.** Son campos de scratch que varios
behaviors sobreescriben con valores centinela:

- `treat_far_home_as_mario()` (`src/game/obj_behaviors_2.c:877-896`) pone
  `oDistanceToMario = 25000.0f` si el objeto está lejos de casa, o `20000.0f` si Mario
  está lejos, y `oAngleToMario = atan2s` **hacia su casa**, no hacia Mario.
- `src/game/spawn_object.c:321` lo inicializa a `19000.0f`.
- Varios behaviors (`chuckya.inc.c`, etc.) lo reasignan a su antojo.

Por eso `rl_collect_enemies()` recalcula ambos desde las posiciones, que sí son verdad
siempre:

```c
f32 dx = m->pos[0] - obj->oPosX;   // etc.
dist   = sqrtf(dx*dx + dy*dy + dz*dz);
angle  = (int32_t)(s16)(atan2s(dz, dx) - m->faceAngle[1]);
```

El `atan2s(dz, dx)` con `d = Mario - enemigo` es la misma convención que
`obj_angle_to_object(enemigo, Mario)` (`object_helpers.c:383`). El cast a `s16` antes del
`int32_t` es el que hace el **wrap correcto del ángulo binario de N64**: sin él, la resta
de dos `s32` se saldría del rango ±32768. Semántica: ángulo *del enemigo hacia Mario*
relativo a la cara de Mario; el ángulo *de Mario hacia el enemigo* es este + `0x8000`
(información equivalente, difieren en una constante).

### 10.8 Enemigos de Bob-omb Battlefield por acto

Fuente: `levels/bob/script.c` (`OBJECT_WITH_ACTS`) + `levels/bob/areas/1/macro.inc.c`.
Los **macro objects no tienen filtro de acto**: están en los seis.

| Enemigo | Cantidad | Actos | Origen |
|---------|----------|-------|--------|
| Bob-omb (`bhvBobomb`) | 11 | 1–6 | `macro_bobomb` |
| Goomba (`bhvGoomba`) | 2 sueltos + 3 spawners de tripleta (≤ 9 más) | 1–6 | `macro_goomba`, `macro_goomba_triplet_spawner` |
| Chain Chomp (`bhvChainChomp`) | 1 | 1–6 | `macro_chain_chomp` @ (260, 735, 1920) |
| King Bob-omb (`bhvKingBobomb`) | 1 | **solo ACT_1** | `script.c:48` @ (1636, 4242, −5567) |
| Koopa the Quick (`bhvKoopa`, bp2 = 2) | 1 | **solo ACT_2** | `script.c:49` @ (−4004, 0, 5221) |
| Koopa normal (`bhvKoopa`, bp2 = 1) | 1 | **ACT_3–6** | `script.c:43` @ (3400, 770, 6500) |
| Bob-omb Buddy (rosa, **excluido**) | 2 | 1–6 | `script.c:36-39` |

Los goombas de los `macro_goomba_triplet_spawner` **solo existen cuando Mario está
cerca**, así que el conteo real fluctúa durante el episodio.

Verificado en caliente (headless, `--speed 20`, frame ~205):

| Acto | Slot 0 observado | Tipos presentes |
|------|------------------|-----------------|
| 1 | goomba (`type=1`, dist 3936) | 1, 4, 5, 6 — `numEnemies = 16` |
| 2 | **Koopa the Quick** (`type=3`, dist 2840) | 1, 3, 4, 6 — `numEnemies = 16` |

### 10.9 Regla de versión (recordatorio)

Este bloque subió `RL_STATE_VERSION` de **2 a 3**. `SHM_VERSION` en
`gymnasium_env/envs/sm64_connection.py` y `SHM_FMT` se actualizaron **en el mismo
commit**: si no, `SM64Connection` aborta el arranque con el mensaje
"Recompila el juego…" (la comprobación de `head['version']` del §9.6), que es
precisamente el comportamiento deseado frente a un binario viejo.

**La versión vigente es la `4`** (2026-12-09): los metadatos del hold
(`framesHeld`/`publishReason`/`healthMin`, §9.6.1) subieron 3 → 4 siguiendo la misma
regla, y el lado Python (`SHM_VERSION = 4`, `SHM_FMT` con `'IIi'` antes de la `'I'`
final, `_FIELDS` y el assert de 560 bytes) se tocó en el mismo commit.

### 10.10 Pendiente

- El `observation_space` del entorno Gymnasium **no** incluye todavía los enemigos
  (decisión explícita: va en otro commit).
- `action` se publica como `oAction` crudo. Su significado depende del behavior
  (`GOOMBA_ACT_*`, `KOOPA_ACT_*`, `CHAIN_CHOMP_ACT_*`… en
  `include/object_constants.h`); no hay normalización entre tipos.
- No se expone `oHealth` / "muerto vs vivo" más allá de `active`, ni la velocidad del
  enemigo.

---

## §11 Override de spawn de Mario

> Añadido 2026-11-26. Permite arrancar (y respawnear) a Mario en una posición
> arbitraria del área en vez de en el warp del nivel. Pensado para currículo de RL:
> empezar el episodio cerca del objetivo e ir alejándolo.
> **NO afecta al ABI de `rl_state`**: es solo input por CLI, no hay campo nuevo en la
> shm ni cambia `SHM_FMT`. (La versión del ABI es hoy la `4`, pero no por esto: la
> subió el bloque de metadatos del hold, §9.6.1.)

### 11.1 Flags CLI

| Flag | Tipo | Obligatorio | Notas |
|------|------|-------------|-------|
| `--spawn-x <float>` | `f32` | sí (para activar) | clamp a ±32767 con warning a stderr |
| `--spawn-z <float>` | `f32` | sí (para activar) | clamp a ±32767 con warning a stderr |
| `--spawn-y <float>` | `f32` | **no** | si falta → auto-floor con `find_floor()` |
| `--spawn-yaw <deg>` | grados → `s16` | no | `fmodf(deg, 360)` y `* 65536 / 360`; 90° = `16384` |

**El override se activa solo si llegan X **y** Z.** Con solo una (o solo `--spawn-y`)
se imprime un aviso, se resetea `gSpawnHasY` y se usa el comportamiento viejo. El clamp
a ±32767 existe porque `SpawnInfo::startPos` es `Vec3s` (`s16`), no floats.

### 11.2 Globals

Definidos en `src/pc/pc_main.c` (justo antes del bloque de `rl_state`), `extern` en el
header nuevo **`src/pc/spawn_override.h`**. `src/game/mario.c` lo incluye como
`#include "pc/spawn_override.h"` — funciona porque `src` está en `INCLUDE_DIRS`
(`Makefile:386`).

| Global | Tipo | Default | Significado |
|--------|------|---------|-------------|
| `gSpawnOverride` | `s8` | 0 | 1 = override activo (llegaron X y Z) |
| `gSpawnHasY` | `s8` | 0 | 1 = Y explícita; 0 = auto-floor |
| `gSpawnX`, `gSpawnY`, `gSpawnZ` | `f32` | 0 | ya clampados en el parse |
| `gSpawnYaw` | `s16` | 0 | ya en unidades de ángulo N64 |

Hay además dos `static s8 sSpawnHasX / sSpawnHasZ` file-scope en `pc_main.c` (flags de
presencia); no se exportan.

### 11.3 Hook: `init_mario()`, no el warp

El parche va **al principio de `init_mario()`** (`src/game/mario.c:1788`), antes de
`unused80339F10 = 0` y por tanto antes de que la función lea `gMarioSpawnInfo`
(`find_water_level` en la línea ~1855 es el primer lector). Se modifica
`gMarioSpawnInfo->startPos[0..2]` y `startAngle[1]`; el resto de `init_mario`
(`vec3s_to_vec3f`, `find_floor`, clamp al suelo, elección de `ACT_IDLE`/`ACT_WATER_IDLE`)
funciona sin tocarlo.

**Por qué ahí y no en el level script:** `init_mario()` se llama en el arranque y en cada
respawn (`src/game/level_update.c:397, 521, 1188`), y el proceso del juego **no se relanza
entre episodios** (la conexión de Python es dueña de un proceso de larga vida, §9.10). Un
hook en el warp solo cubriría la primera carga.

### 11.4 Política de la Y opcional y fallback

```
if (gSpawnOverride && gMarioSpawnInfo != NULL):
    if gSpawnHasY:            spawnY = gSpawnY
    else:                     find_floor(gSpawnX, 20000.0f, gSpawnZ, &floor)
                              floor != NULL -> spawnY = floorY + 1
                              floor == NULL -> NO parchear startPos (fallback al warp)
    startAngle[1] = gSpawnYaw   // SIEMPRE que el override esté activo
```

Decisión deliberada: el **yaw se aplica incluso en el fallback de posición** (orientar a
Mario no depende de que haya suelo). El ray de `find_floor` se lanza desde `y = 20000`,
por encima de cualquier geometría de BoB.

### 11.5 Comportamiento verificado (headless, BoB acto 1, `--speed 20`)

| Caso | Resultado |
|------|-----------|
| `--spawn-x 1000 --spawn-z 1000 --spawn-yaw 90` | `pos = (1000, 768, 1000)`, `faceAngle[1] = 16384`, `ACT_IDLE`, estable |
| sin flags de spawn | warp original `(-6558, 0, 6464)`, yaw `24576` |
| `--spawn-x 99999 --spawn-z 99999 --spawn-yaw 90` | clamp a 32767 → `find_floor` NULL → fallback al warp (yaw sí aplicado). **No crashea** |
| `--spawn-x 1000 --spawn-y 3000 --spawn-z 1000` | Mario cae desde 3000 y aterriza en 768 con daño de caída (`health 0x880 → 0x680`) |
| `--spawn-x 20000 --spawn-y 1000 --spawn-z 20000` (Y explícita, sin geometría) | **Mario se queda flotando quieto** en `ACT_IDLE`, no cae ni muere. No crashea, pero es un estado inútil para el agente |

Último caso = la única trampa real: con `--spawn-y` explícita **no hay validación de que
haya suelo debajo**, así que una coordenada fuera de la malla deja a Mario en un idle
flotante permanente. Si se quiere la red de seguridad, omitir `--spawn-y` y dejar el
auto-floor.

> **REGLA DURA PARA SONDEOS Y ENTORNOS: no pasar `--spawn-y`.** Omitirla siempre y dejar
> el auto-floor de `find_floor()`. Pasarla es lo que hizo que la primera tanda de sondeos
> del frame skip midiera sobre Mario flotando o cayéndose — de ahí la queja de "Mario
> aparece en otro nivel y con la Y altísima" (ver §12.10 y §12.12.0). Referencia de BoB:
> el spawn canónico es `MARIO_POS(1, 135, -6558, 0, 6464)` (`levels/bob/script.c:101`),
> **Y = 0**, y la Y de suelo típica de la zona de los postes es **768**.

### 11.6 `printf` está stubbeado en `pc_main.c`

Trampa descubierta implementando esto: **`src/pc/pc_main.c:113` tiene un `#define printf`
a secas** (heredado del port). Cualquier `printf` escrito *después* de esa línea —
incluido todo `main()` — se compila a nada, con un warning de `-Wunused-value` como única
pista. Los logs de este subsistema usan **`fprintf(stderr, ...)`**, que no está afectado y
además no se bufferiza. Misma convención que `rl_state.c`.

### 11.7 Pendiente

- El lado Java/Python **no pasa todavía** estos flags: hay que añadirlos a
  `extra_args` de `SM64Connection` / a la CLI de `gymnasium_env.runner` y a
  `java/GameLauncher.java` cuando se quiera exponerlo en la UI.

---

## §12 Frame skip (`--hold-until-decidable` / `--max-hold`)

> Añadido 2026-12-09 (paso 2; el paso 1 fue el bump de ABI a `RL_STATE_VERSION 4`,
> §9.6.1). **Opt-in: sin flags el comportamiento es idéntico al de antes** — un
> `publish` por frame, `framesHeld == 1`, `publishReason == RL_PUB_DISABLED`.
> Implementado en `src/pc/rl_state.c` / `.h` (`rl_state_tick()`, `rl_hold_reason()`,
> `rl_health_min_update()`, helpers `rl_in_level()` / `rl_is_dead()` / `rl_is_star()`)
> + hook en `src/pc/pc_main.c` y propagación en `gymnasium_env/`.

### 12.1 La idea

En modo `--state-sync` el juego avanza **un frame por cada acción recibida**: a 30 fps
nominales, el agente decide 30 veces por segundo, y la mayoría de esas decisiones son
irrelevantes (Mario está en el aire a mitad de salto, en una animación de aterrizaje, en
una cutscene…). El frame skip hace que el juego **mantenga la última acción recibida**
durante los frames en que decidir no cambia nada, y publique solo en los **puntos de
decisión**. Resultado: menos round-trips C↔Python por segundo de juego, sin tocar la
física.

### 12.2 Flags CLI

| Flag | Tipo | Default | Notas |
|------|------|---------|-------|
| `--hold-until-decidable` | flag | **OFF** | enciende el hold. **Requiere `--state-sync`** |
| `--max-hold <N>` | `int` → `uint32_t` | **12** | tope duro de frames por hold; clamp **1..600** no fatal |
| `--air-hold <N>` | `int` → `uint32_t` | **4** | hueco de decisión en el aire: publica cada N frames de vuelo; clamp **0..600** no fatal; **0 = desactivado**. Ver §12.11 |

Globals: `int gRLHoldUntilDecidable`, `uint32_t gRLMaxHold` y `uint32_t gRLAirHold`,
definidos en `rl_state.c` junto al resto de globals del subsistema, `extern` en
`rl_state.h`.
Parseados en `main()` (`pc_main.c`) con `strcmp`/`atoi`, como el resto.

Casos degradados, todos **no fatales** y avisados por `stderr` (recordatorio:
`pc_main.c` tiene un `#define printf` a secas, §11.6 — los logs usan `fprintf(stderr,…)`):

| Situación | Qué pasa |
|-----------|----------|
| `--max-hold` fuera de 1..600 | se recorta y se avisa (`--max-hold N fuera de rango, se usa 1\|600`) |
| `--max-hold` sin `--hold-until-decidable` | aviso tras el bucle de argv: "no tiene efecto sin --hold-until-decidable" |
| `--hold-until-decidable` **sin `--state-sync`** | **el hold se IGNORA** (`rl_hold_reason()` devuelve `RL_PUB_DISABLED`), con aviso en `rl_state_init()` |
| `--max-hold 1` | el hold nunca aguanta: `MAXHOLD` se cumple en el primer frame |
| `--air-hold` fuera de 0..600 | se recorta y se avisa (`--air-hold N fuera de rango, se usa 0 (desactivado)\|600`) |
| `--air-hold` sin `--hold-until-decidable` | aviso tras el bucle de argv: "no tiene efecto sin --hold-until-decidable" |
| `--air-hold > --max-hold` | aviso: gana el más restrictivo (`maxHold`), el hueco aéreo nunca se alcanza |

**Por qué el hold exige `--state-sync`:** sin semáforos Python lee por *polling*; aguantar
frames le **esconde estados** sin que se entere (vería `frame` saltando sin explicación).
Se prefiere ignorar la feature a degradar los datos en silencio.

### 12.3 `rl_hold_reason()` — la condición completa

Devuelve el bitmask `RL_PUB_*` de razones para publicar este frame, o **`0` = seguir
aguantando**. Orden de evaluación (importa):

```c
if (!gRLHoldUntilDecidable || !sSyncMode)  return RL_PUB_DISABLED;   // feature off
if (!rl_in_level(m))                       return RL_PUB_NOT_IN_LEVEL; // CORTA aqui
reason = 0;
if (rl_is_dead(m))                         reason |= RL_PUB_DEAD;
if (rl_is_star(m))                         reason |= RL_PUB_STAR;
if (decidable)                             reason |= RL_PUB_DECIDABLE;
if (sFramesHeld >= gRLMaxHold)             reason |= RL_PUB_MAXHOLD;
if (gRLAirHold != 0
    && (m->action & ACT_FLAG_AIR) != 0
    && sFramesHeld >= gRLAirHold)          reason |= RL_PUB_AIR_GAP;   // §12.11
return reason;
```

**`NOT_IN_LEVEL` se evalúa PRIMERO y corta.** No es cosmético: fuera del nivel Mario no
existe (`health = 0`, `action = 0`), así que `rl_is_dead()` devolvería 1 durante los ~169
frames de carga de BoB (`health < 0x100`) y `publishReason` diría `DEAD` en un episodio
que ni ha empezado. Además significa que **durante la carga se publica cada frame**, que
es lo que quiere `wait_for_level()`.

`decidable`:

```c
group = m->action & ACT_GROUP_MASK;
decidable = (group == ACT_GROUP_STATIONARY || group == ACT_GROUP_MOVING)
            && (m->action & ACT_FLAG_AIR) == 0
            && (m->action & ACT_FLAG_ATTACKING) == 0;
```

| Término | Por qué |
|---------|---------|
| `ACT_GROUP_STATIONARY` (0x00) / `ACT_GROUP_MOVING` (0x40) | Mario en el suelo y en control: aquí el input sí decide |
| `ACT_GROUP_AIRBORNE` / `CUTSCENE` / `AUTOMATIC` / `OBJECT` fuera | el input apenas altera el resultado; mantener la acción es gratis |
| **`ACT_GROUP_SUBMERGED` fuera — decisión explícita** | en **Bob-omb Battlefield no hay agua**, que es el único nivel del TFG. Si Mario acabase sumergido, el hold sale por `MAXHOLD` como cualquier otro estado, no se cuelga |
| `!ACT_FLAG_AIR` (0x800) | hay acciones de grupo STATIONARY/MOVING que ocurren en el aire (p.ej. `ACT_AIR_THROW_LAND`) |
| `!ACT_FLAG_ATTACKING` (0x800000) | deslizamientos y patadas en curso: no interrumpibles, decidir no sirve |

**`MAXHOLD` y su precondición (ojo, aquí hubo un off-by-one).** La comparación es
`sFramesHeld >= gRLMaxHold`, **sin `+ 1`**, porque `rl_state_tick()` incrementa
`sFramesHeld` **antes** de llamar a `rl_hold_reason()`: el frame en curso ya está contado.
Esa es la **precondición de la función** (documentada en `rl_state.c` y en `rl_state.h`), y
hoy su único llamador es `rl_state_tick()`.

Con el `+ 1` que tenía la primera versión, el frame en curso se contaba dos veces y el tope
efectivo era `N - 1`: con `--max-hold 12` se publicaba con `framesHeld == 11`. Corregido
el 2026-12-09. Extremos tras la corrección:

| `gRLMaxHold` | Comportamiento |
|--------------|----------------|
| `1` | `sFramesHeld == 1 >= 1` en el primer frame del hold ⇒ **publica en todos los frames**, equivalente a no tener frame skip |
| `N` | aguanta **exactamente N frames** y publica con **`framesHeld == N`** |

### 12.4 Helpers factorizados (y por qué)

`rl_in_level()`, `rl_is_dead()` y `rl_is_star()` se extrajeron del cuerpo de
`rl_state_publish()` y ahora los usan **tanto `publish` como `rl_hold_reason()`**. Los
sets `sDeathActions[]` / `sStarActions[]` y `action_in_set()` no cambiaron.

El motivo es un bug evitado, no estética: si el hold usara un criterio de "muerto"
distinto del que publica `isDead`, el juego podría **aguantar la acción justo en el frame
en que Python espera el fin del episodio**, y el agente vería la muerte hasta `max_hold`
frames tarde (o nunca, si la acción de muerte termina dentro del hold).

### 12.5 `rl_state_tick()` y la ruta de hold

`pc_main.c` ya **no llama a `rl_state_publish()`** en el hook del frame: llama a
`rl_state_tick()`.

```
rl_state_tick():
    if (sShm == NULL) return;
    rl_health_min_update();        // acumula en TODOS los frames, publicados o no
    sFramesHeld++;                 // antes de decidir => al publicar vale >= 1
    reason = rl_hold_reason();
    if (reason == 0) return;       // RUTA DE HOLD
    rl_publish(reason);
```

**La ruta de hold hace 0 `sem_post` y 0 `sem_wait`.** Es el invariante que mantiene el
handshake **estrictamente alterno** (§9.4): un `sem_post(state)` por cada acción recibida.
Si la ruta de hold hiciera un post "informativo", el contador del semáforo se
desincronizaría y Python acabaría leyendo estados viejos. El controlador
(`controller_rl.c`) sigue leyendo `gRLButtons` / `gRLStickX` / `gRLStickY`, que **no se
tocan** durante el hold: por eso la acción se repite sin código extra.

Estructura interna resultante:

| Función | Rol |
|---------|-----|
| `static void rl_publish(uint32_t reason)` | el cuerpo de la vieja `rl_state_publish()`: escribe todo, fence, `sem_post` + `sem_wait`. **Siempre** toca los semáforos en modo sync |
| `void rl_state_publish(void)` | wrapper legacy: fuerza publicación con `RL_PUB_DISABLED`. Se mantiene público por compatibilidad; el game loop no lo usa |
| `void rl_state_tick(void)` | el hook del frame: publica o aguanta |
| `uint32_t rl_hold_reason(void)` | pública para poder sondearla/testearla |

Tras cada publicación se resetean `sFramesHeld = 0` y `sHealthMinValid = 0` (el siguiente
hold empieza de cero y el acumulador se resiembra en el próximo tick).

### 12.6 `healthMin`: la regla de la carga

```c
rl_health_min_update():
    if (!rl_in_level(m)) { sHealthMinValid = 0; return; }   // NO acumula fuera del nivel
    h = m->health;
    if (!sHealthMinValid) { sHealthMin = h; sHealthMinValid = 1; }  // RESIEMBRA
    else if (h < sHealthMin) sHealthMin = h;
```

**Regla, decidida explícitamente:** el acumulador **no acumula mientras `inLevel == 0`** y
se **resiembra al cruzar `inLevel` de 0 a 1**. Sin esto, el `health = 0` de los ~169
frames de carga de BoB dejaría `healthMin = 0` en el primer hold del episodio, y cualquier
recompensa basada en daño vería una muerte que no ocurrió.

Se acumula en **todos** los frames del hold, también en los que no se publican: si no, un
golpe recibido a mitad de hold y curado antes del final sería invisible para el agente.
Esa es justamente la razón de que `healthMin` exista como campo aparte de `health`.

### 12.7 Lado Python

`gymnasium_env/envs/sm64_connection.py` — `SM64Connection.__init__` acepta
`hold_until_decidable=False`, `max_hold=12`, `air_hold=4`, `speed=1.0`, y `launch()`
añade `--hold-until-decidable --max-hold N --air-hold M` a la línea de comandos cuando
procede (los tres solo si `hold_until_decidable`).

**Timeout derivado** (el cambio que de verdad hacía falta): con el hold activo el tiempo
entre dos estados ya no es "un frame", es **hasta `max_hold` frames**, así que el
`step_timeout` de 2.0 s daba falsos positivos de "juego colgado".

```python
if hold_until_decidable:
    worst_case  = 3.0 * max(1, max_hold) / (30.0 * max(0.1, speed))
    self.timeout = max(timeout, 2.0, worst_case)
```

Margen ×3 sobre el peor caso y suelo de 2.0 s (el default histórico). `speed` **no** se
reenvía al binario desde aquí (viene en `extra_args`): solo se usa para este cálculo, así
que si el llamante no lo pasa, el timeout sale más generoso, nunca más corto.
Valores: `max_hold=12, speed=1.0` → 2.0 s (gana el suelo); `max_hold=60, speed=1.0` → 6.0 s.

El `RuntimeError` de `wait_state()` ahora dice si el frame skip está activo y con qué
`max_hold`, para que un timeout no se lea como desincronización del handshake cuando en
realidad el juego solo estaba aguantando.

`gymnasium_env/runner.py` — flags `--hold-until-decidable`, `--max-hold N` (default 12) y
`--air-hold N` (default 4) que se propagan a `SM64Connection` junto con `speed=args.speed`;
la línea de log de arranque muestra `hold=on/off`, `max_hold` y `air_hold`.
**`killer.py` no se tocó** (su `step()` está vaciado a propósito).

**El timeout derivado NO se tocó**: sigue calculándose con `max_hold`, que es el peor caso
real (el hueco aéreo solo puede acortar el tiempo entre publicaciones, nunca alargarlo).

### 12.8 Pendientes conocidos

- **`enemiesDefeated` / snapshot de `enemies[]` durante el hold: NO implementado.** Hoy
  `enemies[]` es una **foto del frame de publicación**: si un enemigo muere o se aleja a
  mitad de hold, el agente nunca ve ese estado intermedio, y no hay ningún contador tipo
  `enemiesDefeated` que lo acumule como hace `healthMin` con el daño. Decisión aplazada
  a propósito, pendiente de discutir.
- **`ACT_GROUP_SUBMERGED` fuera de los decidibles por decisión explícita** (no hay agua en
  BoB). Si el TFG se extendiera a JRB/DDD/WDW hay que revisar §12.3.
- El lado **Java** no expone todavía estos tres flags en la UI; hay que añadirlos a
  `java/GameLauncher.java` / `java/LevelSelector.java` cuando se quiera configurar desde
  el launcher.
- Comportamiento ante muerte, estrella, agarrar un poste y `--spawn-y` sin suelo: **no
  sondeado todavía** (es el paso siguiente del plan).

### 12.9 Verificación empírica (`.claude/scripts/probe_frame_skip.py`)

Script de sondeo: **lanza el juego** headless en BoB acto 1 (`--no-music --speed 20`),
espera a `wait_for_level()` y alterna `A_BUTTON` / neutro imprimiendo por publicación
`frame`, `Δframe`, `framesHeld`, `action` y `publishReason` descodificado a nombres de bit.
Cierra la conexión en un `finally` para no dejar shm ni semáforos huérfanos.

```bash
.venv/bin/python3 .claude/scripts/probe_frame_skip.py --max-hold 60 --ticks 30
.venv/bin/python3 .claude/scripts/probe_frame_skip.py --max-hold 1   # baseline
.venv/bin/python3 .claude/scripts/probe_frame_skip.py --no-hold      # baseline real
```

**El script ALTERNA A y neutro a propósito.** El juego calcula
`buttonPressed = button & (button ^ buttonDown)`, así que A solo cuenta en la transición
suelto→pulsado: con A mantenido fijo Mario salta una vez y luego nada, lo que haría
*parecer* roto el frame skip cuando lo roto sería el sondeo.

Resultados medidos (2026-12-09, headless, `--speed 20`, nivel cargado en **169 frames**):

| Config | Observado |
|--------|-----------|
| `--max-hold 60` | Un salto = **UNA** publicación. **0/30 publicaciones con `ACT_FLAG_AIR`**: el agente nunca decide en el aire. Ningún `MAXHOLD` (el salto acaba antes de 60) |
| `--max-hold 5` | 14/16 tics salen por `MAXHOLD` con `framesHeld` **exactamente 5** (nunca 4) |
| `--max-hold 1` | `framesHeld == 1` en el 100% de los tics, una publicación por frame, `Δframe == 1` |
| `--no-hold` | idéntico al anterior frame a frame, solo cambia `publishReason`: `DISABLED` en vez de `MAXHOLD` |

**Rango esperado de `framesHeld` para un salto: 15-30**, con este desglose por tipo de
salto (los dos valores son **correctos y reproducibles**, el 27 no es una anomalía):

| Salto | `action` publicada | `framesHeld` |
|-------|--------------------|--------------|
| simple (`ACT_JUMP`) | `ACT_JUMP_LAND` (0x04000470) | **22** |
| doble (`ACT_DOUBLE_JUMP`) | `ACT_DOUBLE_JUMP_LAND` (0x04000472) | **27** (sube más alto, tarda más en caer) |

El rango inicial que se estimó (15-25) era el del salto simple y dejaba fuera el doble
salto; se amplió a 15-30 en el script y aquí.

**Invariante `Δframe == framesHeld`: OK en el 100% de los tics** de las cuatro pasadas.
Es la comprobación que detectaría frames avanzando sin contabilizarse.

Dos lecturas no obvias del log:

- **Los tics de neutro publican con `framesHeld = 1`.** No es un fallo: tras aterrizar,
  `ACT_JUMP_LAND` es grupo MOVING sin `AIR` ni `ATTACKING`, o sea **decidible**, así que
  mientras Mario siga en el suelo se publica cada frame. El ahorro viene de los frames de
  vuelo, no de los de suelo.
- **`DECIDABLE|MAXHOLD` simultáneos** aparecen cuando el frame en que Mario toca suelo es
  justo el que agota el tope. Confirma que `publishReason` es un bitmask y no un enum.

### 12.10 Casos límite sondeados — PRIMERA TANDA, PARCIALMENTE INVÁLIDA

> **⚠ LEER §12.12 ANTES QUE ESTO.** Esta tanda se montó con **`--spawn-y` explícita**
> (1500 / 1000) y, en el caso de la muerte, **en otro nivel (LLL, `--level 22`)**. Las
> dos cosas están ahora prohibidas en los sondeos (ver la regla dura al principio de
> §12.12): `--spawn-y` sin suelo debajo deja a Mario flotando o cayéndose, que es
> exactamente la sensación de "Mario aparece en otro nivel y con la Y altísima" de la
> que se quejó el usuario. Los casos **muerte** y **poste/`ACT_GROUP_AUTOMATIC`** se han
> **vuelto a medir en BoB y sin `--spawn-y`** en §12.12; esos son los números válidos.
> Lo de aquí se conserva solo como histórico.
>
> **Dato de esta tanda que además es FALSO:** "la vida se regenera estando quieto". En
> tierra **no hay regeneración ninguna**: `update_mario_health()`
> (`src/game/mario.c:1456-1495`) solo sube `health` con `healCounter > 0` (corazones,
> monedas) o nadando cerca de la superficie; el resto del tiempo solo baja con
> `hurtCounter`. Y hay un suelo duro: `if (m->health < 0x100) m->health = 0xFF`, así que
> `health` se queda clavada en **0x00FF** al morir (es el valor que se ve en los logs).

#### (histórico) Casos límite sondeados con render y `--spawn-y`

Mismo script, con `--render` (funciona en WSLg, `DISPLAY=:0`) y los casos montados con
`--input neutral` + `--extra-arg`. **Ojo con argparse: los extras hay que pasarlos con
`=`** (`--extra-arg=--spawn-x --extra-arg=-4268`), si no se los come como opciones propias.

#### Poste / `ACT_GROUP_AUTOMATIC` — el test de la salida de emergencia ✅

Mario cae encima de un árbol de BoB (`special_bubble_tree` @ `(-4268, 0, 4768)`,
de `levels/bob/areas/1/collision.inc.c`) y lo agarra:

```bash
probe_frame_skip.py --render --input neutral --max-hold 30 --ticks 12 --speed 1 \
  --step-timeout 30 --extra-arg=--spawn-x --extra-arg=-4268 \
  --extra-arg=--spawn-y --extra-arg=1500 --extra-arg=--spawn-z --extra-arg=4768
```
```
 tic   frame dframe held      in    hp hpMin   posY     action     act_name          publishReason
   0     230     30   30      IN 0x0880 0x0880  400.0 0x08100340  ACT_HOLDING_POLE   MAXHOLD
   1     260     30   30      IN 0x0880 0x0880  400.0 0x08100340  ACT_HOLDING_POLE   MAXHOLD
   ... los 12 tics idénticos, framesHeld == 30 clavado
```

`ACT_HOLDING_POLE = 0x08100340` → grupo `0x140 = ACT_GROUP_AUTOMATIC`, **no decidible y
no termina solo**: sin la salida por `MAXHOLD` el episodio se colgaría para siempre.
Sale por `MAXHOLD` cada 30 frames exactos, `Δframe == framesHeld` siempre, **el episodio
no se cuelga**. Es el test que valida la salida de emergencia.

#### Muerte ✅ (verificada en LLL, no en BoB — ver nota)

```bash
probe_frame_skip.py --render --input neutral --max-hold 30 --speed 2 --step-timeout 60 \
  --stop-on DEAD --level 22 --extra-arg=--spawn-x --extra-arg=0 --extra-arg=--spawn-z --extra-arg=0
```
```
   0     201     30   30      IN 0x0880 0x0880    -0.0 0x00001333  (entrada nivel)  MAXHOLD
   1     212     11   11      IN 0x0880 0x0880    -0.0 0x0C400201  ACT_IDLE         DECIDABLE
   2     242     30   30      IN 0x0580 0x0580  1128.0 0x010208B7  (burning fall)   MAXHOLD
   3     272     30   30      IN 0x0400 0x0400   388.0 0x010208B7  (burning fall)   MAXHOLD
   4     302     30   30      IN 0x0280 0x0280  1036.0 0x010208B7  (burning fall)   MAXHOLD
   5     328     26   26      IN 0x00FF 0x00FF   456.0 0x010208B7  (burning fall)   DEAD
```

**La muerte NO queda escondida detrás del hold:** el tic 5 publica con `framesHeld = 26`,
**no 30** — el hold se corta en el frame exacto en que `health` cruza por debajo de
`0x100`, en vez de esperar al tope. Reproducible bit a bit con y sin render.

**Nota honesta: el caso se montó en Lethal Lava Land (`--level 22`), no en BoB.** En BoB
**no se consiguió** provocar una muerte con input scripteado; lo intentado y medido:

| Intento en BoB | Resultado |
|----------------|-----------|
| 20000 unidades de caída (`--spawn-y 20000`) | daño de caída `0x880 → 0x480` (4 segmentos). **No mata**, y la vida se regenera estando quieto |
| 4 bob-ombs a ~400 u, Mario quieto, 1200 frames | **una** explosión: `0x880 → 0x680`, luego regeneración. No vuelven a aparecer |
| 12 bob-ombs en anillo de 260 u | ninguna explosión en 900 frames (probablemente estallan durante la carga) |
| caída de 20000 + anillo de 12 bob-ombs a 500-940 u | solo el daño de la caída; las bob-ombs no llegan a un Mario inmóvil |

El predicado de muerte es **independiente del nivel** (`rl_is_dead()` mira
`health < 0x100` y el set `sDeathActions`), así que la verificación en LLL vale para el
mecanismo; lo que no se ha podido hacer es una muerte reproducible en BoB sin agente.

#### Estrella ❌ no verificada empíricamente

**No es viable sin un agente entrenado.** Las seis estrellas de BoB exigen derrotar a King
Bob-omb, ganar una carrera, usar el cañón o encontrar 8 monedas rojas: nada de eso se
alcanza alternando A y neutro. Se deja **explícitamente sin verificar** en vez de montar
un test que no probaría nada. Lo que sí se puede afirmar por lectura de código: `STAR`
recorre **exactamente el mismo camino** que `DEAD` en `rl_hold_reason()` (mismo
`action_in_set()` sobre otro set, mismo OR, misma posición en la condición), y `DEAD` está
medido cortando el hold en el frame exacto.

#### `--spawn-y` sin suelo ✅

```bash
probe_frame_skip.py --render --input neutral --max-hold 30 --ticks 10 --speed 1 \
  --step-timeout 30 --extra-arg=--spawn-x --extra-arg=20000 \
  --extra-arg=--spawn-y --extra-arg=1000 --extra-arg=--spawn-z --extra-arg=20000
```

Los 10 tics: `ACT_IDLE` (0x0C400201), `posY = 1000.0` fijo, `framesHeld = 1`,
`publishReason = DECIDABLE`. El frame skip **no agrava ni esconde** el caso documentado en
§11.5: Mario flota quieto y, al ser un estado decidible, se publica cada frame igual que
sin frame skip. Sigue siendo un estado inútil para el agente, pero perfectamente visible.

#### Trampa encontrada: `--render` y el timeout derivado

Con render el timeout derivado (que usa los **30 fps nominales**) es **optimista**: la
primera pasada del poste con `--render --speed 5` reventó en el tic 1 con
`RuntimeError: Timeout de 2.000s` y el log del juego lleno de `Dropping frame`. Render por
WSLg va muy por debajo de 30 fps × speed, así que 30 frames de hold tardan más de 2 s de
reloj. Por eso el script tiene `--step-timeout` (default 2.0): **con `--render` hay que
subirlo** (se usó 30-60 s). No es un fallo del frame skip, es que el peor caso real depende
del render, que el cálculo no modela.

### 12.11 Hueco de decisión en el aire (`--air-hold N`)

> Añadido 2026-12-09. **Default 4 frames, activo en cuanto se usa
> `--hold-until-decidable`** (a diferencia del hold, que es opt-in global).
> `--air-hold 0` lo desactiva y restaura el comportamiento anterior (aguantar hasta
> aterrizar). **No bumpea el ABI**: solo añade un bit al bitmask `publishReason`
> (ver nota en §9.6.1). `RL_STATE_VERSION` sigue siendo `4`.

#### El problema que resuelve

El filtro de decidibilidad de §12.3 excluye `ACT_FLAG_AIR`, así que con el hold
encendido el agente **nunca** recibía el testigo mientras Mario volaba (medido: 0/30
publicaciones con `ACT_FLAG_AIR`, §12.9). Consecuencia real, no teórica: **dive (B),
ground pound (Z) y patada aérea (A/B) se piden DURANTE `ACT_JUMP`**, así que eran
inalcanzables para la política. En Bob-omb Battlefield el dive y el ground pound
importan, así que era una pérdida de expresividad, no una optimización.

#### Implementación

Término nuevo al final de `rl_hold_reason()`, OR-eado como los demás:

```c
if (gRLAirHold != 0u && (m->action & ACT_FLAG_AIR) != 0
    && sFramesHeld >= gRLAirHold) {
    reason |= RL_PUB_AIR_GAP;
}
```

| Detalle | Por qué |
|---------|---------|
| `ACT_FLAG_AIR`, **no** `ACT_GROUP_AIRBORNE` | es exactamente el **complemento** del filtro que ya usa la condición de decidibilidad, así que cubre también las acciones de grupo STATIONARY/MOVING que se ejecutan en el aire (p.ej. `ACT_AIR_THROW_LAND`). Con el grupo quedarían fuera |
| comparación **sin `+ 1`** | misma precondición que `MAXHOLD` (§12.3): `rl_state_tick()` incrementa `sFramesHeld` **antes** de llamar, el frame en curso ya está contado. Ahí hubo un off-by-one una vez, no se reintroduce |
| `gRLAirHold == 0` ⇒ desactivado | el guard va primero y cortocircuita |
| se OR-ea, no se prioriza | si `--air-hold > --max-hold` **gana el más restrictivo (`maxHold`)** y el hueco aéreo nunca se alcanza. `pc_main.c` lo avisa por `stderr` al arrancar. Con los defaults (4 y 12) salta primero el aéreo, que es lo correcto |

#### Por qué el default es 4

Un salto simple dura ~22 frames de vuelo (§12.9). Con `N = 4` el agente recibe ~5
oportunidades de decidir por salto: suficiente para encadenar la pulsación aérea (que
necesita una sola transición suelto→pulsado) y para elegir *cuándo* hacerla (dive
temprano vs. ground pound al caer), sin volver a los 22 round-trips por salto que
tendría `N = 1`. Es el compromiso entre expresividad y throughput; subirlo a 8 daría ~2
decisiones por salto y bajarlo a 1 anularía el ahorro en el aire.

#### Resultado medido (2026-12-09, headless, BoB `--level 9 --star 1`, `--speed 20`, `--max-hold 12 --air-hold 4`)

Sondeo: `probe_frame_skip.py --input dive` (patrón nuevo; ver §12.9). Reproducido dos
veces, idéntico frame a frame:

```
  39     211      1    1      IN   128.0 0x04000440   -   32.0  ACT_WALKING      DECIDABLE
  40     215      4    4      IN   304.0 0x03000880 AIR   30.2  ACT_JUMP         AIR_GAP
  41     219      4    4      IN   415.9 0x0188088A AIR   45.8  ACT_DIVE         AIR_GAP
  42     223      4    4      IN   463.9 0x0188088A AIR   46.4  ACT_DIVE         AIR_GAP
  ...
  46     247     12   12      IN    -0.0 0x00880456   -   35.4  ACT_DIVE_SLIDE   MAXHOLD
```

- **El dive es alcanzable:** B mandada en el tic 41 (el primer tic con `ACT_FLAG_AIR` +
  `AIR_GAP`, `framesHeld = 4`, `action = ACT_JUMP`) ⇒ la publicación siguiente trae
  `action = 0x0188088A = ACT_DIVE`. ✅
- **6/60 publicaciones con `ACT_FLAG_AIR`, las 6 con `AIR_GAP`** y `framesHeld == 4`
  exacto en todas. Antes eran 0.
- **Invariante `Δframe == framesHeld`: OK en el 100% de los 60 tics**, en las dos pasadas.
- `MAXHOLD` sigue funcionando: 6 tics con `framesHeld == 12` exacto durante
  `ACT_DIVE_SLIDE` / `act_id=0x186` (ambos no decidibles y **de suelo**, así que el
  hueco aéreo no aplica y sale el tope duro).

#### Trampa del sondeo: el dive exige `forwardVel > 28`

El primer intento salió **`ACT_JUMP_KICK` (0x018008AC), no `ACT_DIVE`**, y no era un
fallo del hueco aéreo: `src/game/mario_actions_airborne.c:110` es
`set_mario_action(m, m->forwardVel > 28.0f ? ACT_DIVE : ACT_JUMP_KICK, 0)`. Con un salto
parado (`forwardVel ≈ 0`) la B en el aire da patada, no plancha. Por eso el patrón
`dive` del script mantiene el **stick adelante en todos los tics** y hace **40 tics de
carrerilla** antes de saltar (`--run-tics`, `forwardVel` medido al pulsar A: **31.97**).

La otra trampa, la ya documentada: `buttonPressed = button & (button ^ buttonDown)`, así
que B solo cuenta en la transición suelto→pulsado. El patrón nunca manda B en dos tics
seguidos (tras la B vuelve a stick-sin-botones).

#### Consecuencia para los entornos Gymnasium futuros

Con el hueco aéreo el agente **recibe tics en el aire donde solo un subconjunto de
acciones tiene efecto** (B, Z, A sirven; el stick apenas, y nada de lo de suelo). Si un
entorno quiere **enmascarar el espacio de acciones según si Mario está en el aire**, el
campo **`inAir` ya se publica** en la shm (§9.8) y no hace falta ningún campo nuevo:
basta leerlo del estado del tic. Alternativa sin máscara: dejar que la política aprenda
qué acciones son no-ops en el aire, a costa de muestras.

### 12.12 Casos límite — SEGUNDA TANDA, la válida (BoB, sin `--spawn-y`)

> 2026-12-09, tras el hueco aéreo. Sustituye a §12.10 para los casos de muerte y
> `ACT_GROUP_AUTOMATIC`. Todo en **Bob-omb Battlefield (`--level 9 --star 1`)**, el
> único nivel del TFG.

#### 12.12.0 Reglas duras de cualquier sondeo (esto es lo que evita repetir el error)

1. **Siempre `--level 9`.** Si un caso no es alcanzable en BoB, se reporta como "no
   sondeable en BoB" y **no** se monta en otro nivel.
2. **NUNCA pasar `--spawn-y`.** Omitirla deja el **auto-floor con `find_floor()`**
   (§11.4), que es el único camino seguro. Con `--spawn-y` explícita no hay validación
   de que haya suelo debajo: Mario se queda flotando en `ACT_IDLE` o cae, y el sondeo
   mide sobre un estado roto. El spawn canónico de BoB es
   `MARIO_POS(1, 135, -6558, 0, 6464)` (`levels/bob/script.c:101`), **Y = 0**.
3. **X/Z dentro de la malla de BoB**, elegidas leyendo
   `levels/bob/areas/1/collision.inc.c` / `macro.inc.c` / `script.c`, no a ojo.
4. **Guarda de cordura en el script, antes de medir nada.** `probe_frame_skip.py`
   imprime **siempre** la línea `[probe] spawn: pos=(...) yaw=... action=... inLevel=...
   fVel=... health=...` y **aborta con código 3** (`TEST INVALIDO, guarda de cordura
   del spawn`) si `inLevel == 0`, si la acción inicial es aérea o `ACT_FREEFALL`, o si
   `|posY - --expect-y| > --expect-y-tol` (default 50). Así ya no se puede medir sobre
   un spawn malo sin darse cuenta.
5. **Trampa nueva documentada: el stick es RELATIVO A LA CÁMARA, no al yaw de Mario.**
   Con `--spawn-yaw 180` en `(-4268, _, 5168)` y stick adelante, Mario **no** va hacia
   el árbol que tiene delante: avanza en dirección ≈ `(+0.59, −0.81)` en (X, Z). Por eso
   el script tiene `--show-xz`: se mide la dirección real y se recoloca el spawn para que
   la trayectoria pase por el objetivo. Sin esto, el primer intento de agarrar el árbol
   falló pasando 800 unidades al lado.

#### 12.12.1 Muerte en BoB ✅ (Chain Chomp, sin `--spawn-y`)

El Chain Chomp de BoB (`macro_chain_chomp` @ `(260, 735, 1920)`) es la **única fuente de
daño repetible y scripteable** que se encontró en el nivel: pega **0x300 por embestida**
(3 segmentos) y vuelve a embestir sola. Mario parado a ~140 unidades (`--spawn-x 260
--spawn-z 2060`, Y por auto-floor = 768) muere en ~400 frames sin tocar el mando.

**Pasada que de verdad demuestra que el hold NO esconde la muerte** (`--max-hold 60
--air-hold 0`, headless, `--speed 20`; Mario salta en el sitio para que el golpe fatal le
pille en el aire, que es un estado **no decidible**):

```
  70     379     22   22      IN 0x0280 0x0280   768.0 0x04000470   -   ACT_JUMP_LAND   DECIDABLE
  71     380      1    1      IN 0x0280 0x0280   768.0 0x04000470   -   ACT_JUMP_LAND   DECIDABLE
  72     395     15   15      IN 0x00FF 0x00FF  1128.0 0x010208B2 AIR   (HARD_FWD_AIR_KB) DEAD
```

- `framesHeld = 15` **con un presupuesto de 60**: el hold se corta en el frame exacto en
  que `health` cruza por debajo de `0x100` (queda en `0x00FF`), no espera al tope. ✅
- La acción es `0x010208B2 = ACT_HARD_FORWARD_AIR_KB` (grupo AIRBORNE, **no** decidible)
  y `--air-hold 0`, así que sin el bit `DEAD` ese hold habría seguido hasta 60.
- `publishReason = DEAD` **solo** (ni DECIDABLE ni MAXHOLD).
- Invariante `Δframe == framesHeld`: OK en los 73 tics.

Con los **defaults** (`--max-hold 12 --air-hold 4`) y Mario quieto, la muerte llega en
`ACT_HARD_BACKWARD_GROUND_KB` (`0x00020460`), que **es decidible** (grupo MOVING, sin AIR
ni ATTACKING), así que se publicaba cada frame y el tic de la muerte sale con
`framesHeld = 1` y `publishReason = DECIDABLE|DEAD`. También correcto, pero **no prueba
nada sobre el hold**: de ahí la pasada de arriba.

Lo que **no** funcionó para matar en BoB (números crudos, por si alguien lo reintenta):

| Intento (sin `--spawn-y`, Mario quieto) | Resultado |
|---|---|
| 11 bob-ombs en anillo de 600-900 u sobre el spawn canónico, 400 tics | **una sola** explosión: `0x880 → 0x680` (−0x200) en el tic 31; las otras 10 no llegan nunca. 0 muertes |
| 11 bob-ombs en línea sobre la trayectoria de marcha, `--input forward`, 600 tics | **cero** impactos, `health = 0x880` todo el rato (Mario acabó empujando contra geometría, `fVel ≈ −0.6`) |
| Chain Chomp a 280 u (`--spawn-z 2200`), 200 tics | **un** impacto `0x880 → 0x580` (−0x300) y luego nada: el retroceso le saca de alcance |
| Chain Chomp a 140 u (`--spawn-z 2060`) | ✅ **muere**: `0x880 → 0x00FF` en ~400 frames |

#### 12.12.2 `ACT_GROUP_AUTOMATIC` en BoB ✅ (árbol de `(-4268, 0, 4768)`, sin `--spawn-y`)

Es el **test de la salida de emergencia**: `ACT_HOLDING_POLE` no termina solo, así que sin
`MAXHOLD` el episodio se colgaría para siempre. Montaje: spawn en
`(-4563, _, 5173)` con `--spawn-yaw 180` (auto-floor ⇒ Y = 0) y patrón nuevo
`--input pole` (corre y alterna A hasta agarrar algo del grupo AUTOMATIC, y **después
suelta todo el input para siempre**). `--max-hold 30 --air-hold 4`.

```
   8     201      4    4   AIR  21.6   -4388/4828  ACT_DOUBLE_JUMP     AIR_GAP
   9     231     30   30     -   0.0   -4268/4768  ACT_CLIMBING_POLE   MAXHOLD
  10     261     30   30     -   0.0   -4268/4768  ACT_HOLDING_POLE    MAXHOLD
  ...   (tics 10..24 idénticos: ACT_HOLDING_POLE, framesHeld == 30 clavado)
```

- Mario agarra el árbol (`ACT_CLIMBING_POLE 0x00100343` → `ACT_HOLDING_POLE 0x08100340`,
  ambos grupo `0x140 = ACT_GROUP_AUTOMATIC`).
- **16 tics salen por `MAXHOLD` con `framesHeld == 30` exacto** y `Δframe == framesHeld`
  en los 25 tics: **el episodio no se cuelga**. ✅
- No se consiguió un **ledge grab** scripteado; el poste/árbol cubre el mismo criterio
  (grupo AUTOMATIC que no termina solo) y además es reproducible, así que se usó ese.

#### 12.12.3 `--air-hold 0` ✅ (vuelve al comportamiento anterior)

`--input jump-alt --max-hold 60 --air-hold 0 --ticks 30`, spawn canónico (sin ningún
`--spawn-*`), headless `--speed 20`:

- **0/30 publicaciones con `ACT_FLAG_AIR`** y **0/30 con `AIR_GAP`**.
- `framesHeld` por salto: **22** (simple, `ACT_JUMP_LAND`) y **27** (doble,
  `ACT_DOUBLE_JUMP_LAND`), 0 tics por `MAXHOLD`.
- Es **exactamente** la tabla de §12.9 antes de que existiera el hueco aéreo: el flag a 0
  restaura el comportamiento previo bit a bit. ✅

#### 12.12.4 `--air-hold 20 > --max-hold 12` ✅ (gana el más restrictivo)

- Aviso al arrancar: `[rl_state] --air-hold 20 > --max-hold 12: gana el mas restrictivo
  (maxHold), el hueco aereo nunca se alcanza`.
- Medido: **0/20 publicaciones con `AIR_GAP`**; 10/20 salen por `MAXHOLD` con
  `framesHeld == 12` exacto (y 10 de esas publicaciones **sí** son aéreas: el tope duro
  corta el vuelo a los 12 frames, simplemente no es el hueco aéreo quien lo hace). ✅

#### 12.12.5 Estrella ❌ sigue sin sondear (y no se va a forzar)

Las seis estrellas de BoB exigen derrotar a King Bob-omb, ganar la carrera del Koopa,
usar el cañón o juntar 8 monedas rojas repartidas por todo el nivel: nada de eso se
alcanza con input scripteado sin un agente entrenado, y **la regla de no salir de BoB
impide montarlo en otro nivel**. Se deja explícitamente sin verificar. Lo que sí se puede
afirmar por lectura de código es lo de siempre: `STAR` recorre **el mismo camino** que
`DEAD` en `rl_hold_reason()` (mismo `action_in_set()` sobre otro set, mismo OR, misma
posición), y `DEAD` está ahora medido **cortando el hold a 15 de 60 frames** (§12.12.1).

#### 12.12.6 Pasadas con render (solo para mirar, no son la medida)

Los números que valen son los headless de arriba. Para que el usuario viese el
comportamiento se repitieron **dos** casos con `--render --speed 2 --step-timeout 60`
(WSLg, `DISPLAY=:0`): el **árbol/`MAXHOLD`** y la **muerte por Chain Chomp**. Resultado:
**idénticos tic a tic y frame a frame a las pasadas headless** (mismos `frame`, `framesHeld`,
`action` y `publishReason`; el log de render del árbol y el headless son byte a byte el
mismo salvo la cabecera). Con `--speed 2` y `--step-timeout 60` **no hubo ningún timeout**;
el recordatorio de §12.10 sigue vigente: con render el timeout derivado (30 fps nominales)
es optimista y hay que subir `--step-timeout` a mano.

#### 12.12.7 Patrones de input nuevos en `probe_frame_skip.py`

| Patrón | Qué hace | Para qué |
|--------|----------|----------|
| `fwd-jump-alt` | stick adelante siempre + A alternado | meterse en un árbol/poste o en una cornisa |
| `pole` | `fwd-jump-alt` hasta entrar en `ACT_GROUP_AUTOMATIC`, luego **neutro para siempre** | test de la salida de emergencia por `MAXHOLD` |
| `dive` | carrerilla (`--run-tics`) + A + B en el primer tic `AIR`+`AIR_GAP` | §12.11 |

Flags nuevos: `--air-hold`, `--run-tics`, `--expect-y` / `--expect-y-tol` (guarda de
cordura), `--show-xz` (dirección real de marcha).
