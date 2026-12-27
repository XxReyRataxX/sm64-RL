# Design

## Context

Ver `proposal.md` → *Why* para la motivación. Resumen del estado actual necesario para entender las decisiones:

- El estado RL se publica desde C a Python por memoria compartida POSIX. El layout está versionado en `src/pc/rl_state.h` (`RL_STATE_VERSION`, hoy 4).
- Hoy `src/pc/rl_state.c::rl_collect_enemies()` recorre las listas de objetos del juego, clasifica cada enemigo con `rl_enemy_type_of()`, calcula `distToMario` y `angleToMario` relativos y los ordena por distancia, dejando los 16 más cercanos en `RLEnemy enemies[16]`.
- El hook por frame es `rl_state_tick()` llamado desde `src/pc/pc_main.c`, que acaba invocando `rl_publish()`.
- El lado Python lo lee en `gymnasium_env/envs/sm64_connection.py` (`SHM_FMT`, lista `_FIELDS`, helpers `enemy_slots`).
- La iteración idiomática sobre objetos activos usa `gObjectLists` + listas doblemente enlazadas con centinela (`OBJ_LIST_PUSHABLE`, `OBJ_LIST_GENACTOR`, `OBJ_LIST_DESTRUCTIVE` cubren los enemigos de BoB). El filtro por behavior es `obj_has_behavior(obj, bhvX)`.
- Mario mide `hitboxHeight = 160.0` unidades. El Goomba agro a `oDistanceToMario < 3000.0` y embiste a ~500. Chain Chomp mata quieto a ~140u.

Constraint importante: los campos `oDistanceToMario` / `oAngleToMario` del objeto NO son fiables (son scratch con centinelas 19000/25000). Hay que recalcular distancia y ángulo desde las posiciones, igual que ya hace `rl_collect_enemies()`.

## Goals / Non-Goals

**Goals:**

- Sustituir el array `RLEnemy[16]` por un tensor polar `(8, 3, 4)` + dos escalares (`distToNearestEnemy`, `numEnemiesInRadius`) publicado en el mismo SHM.
- Hacerlo en **una sola pasada** por los objetos activos: la pasada que ya hace `rl_collect_enemies()` cambia a `rl_polar_grid_build()` y actualiza también los escalares.
- Mantener la semántica "frame-coherente" (no frames a medio escribir) que ya garantiza `rl_publish()`.
- Dejar el C side configurable por constantes (`#define` en una cabecera) para poder afinar sectores/anillos/radio sin tocar la lógica.

**Non-Goals:**

- No se modifica el comportamiento del juego (física, IA de enemigos, animaciones).
- No se cubre la UI del launcher Java: el runner Python es el único consumidor del SHM.
- No se mantiene retrocompatibilidad con `RLEnemy` ni con checkpoints RL anteriores.
- Esta change no implementa el algoritmo de reward final (penalizaciones y bonus concretos); solo expone las señales necesarias. La política de reward se ajustará en una iteración posterior dentro del mismo ticket si da tiempo, o quedará como seguimiento.
- No se añaden Koopa, Koopa the Quick ni Bob-omb rosa a la lista blanca; su clasificación en la rejilla queda como posible extensión futura.

## Decisions

### D1 — Dimensiones: 8 sectores × 3 anillos × 4 tipos

**Elegido.** 8×3×4 = 96 enteros. Suficiente resolución angular (45° por sector cubre "delante / delante-izq / izq / …") y 3 anillos permiten distinguir "contacto inminente" vs "cerca" vs "en la zona". Más fino (12×4) no aporta señal útil para PPO y encarece la observación.

Alternativas descartadas:

- 6×2: pierde la distinción "delante vs delante-izq" y colapsa "cerca" con "medio".
- 12×4: más parámetros que entrenar sin evidencia de ganancia; se puede subir luego si hace falta.

### D2 — Valor por celda: conteo entero

**Elegido.** `uint32` por celda (en la práctica cabe en `uint8`, pero alineamos a 32 bits para que el struct sea limpio y el `SHM_FMT` con `I` sea trivial).

Alternativas descartadas:

- **Binario**: pierde la distinción entre "un Goomba" y "tres Goombas apiñados", que es información relevante para el riesgo.
- **Continuo (distancia del más cercano por celda)**: aporta precisión pero introduce ruido y acopla la observación al ordenamiento interno; `distToNearestEnemy` global ya cubre la señal "qué tan cerca estoy del peligro".

### D3 — Rotación por yaw de Mario

**Elegido.** Se calcula `angleRel = angleToMario - gMarioState->faceAngle[1]` y se mapea al sector; así el sector 0 es siempre "delante de Mario".

Rationale: la política aprende una regla espacial independiente de la orientación global del mundo ("si hay un Bob-omb en el sector 0 cerca, esquiva") sin tener que inferir la relación entre su propio yaw y las coordenadas del mundo. Alternativa (rejilla fija al mundo) descartada porque hace la tarea de la red innecesariamente más difícil.

### D4 — Cortes de anillos: 500 / 1000 / 2000

**Elegido.** Anillo 0 `[0, 500)` = zona de embestida / contacto inminente (coincide con los ~500 de aggro de embestida del Goomba y el radio típico de daño de Bob-omb). Anillo 1 `[500, 1000)` = "cerca". Anillo 2 `[1000, 2000)` = "en la zona".

Alternativa considerada: subir el anillo externo a 3000 para cubrir el aggro completo del Goomba. **Descartada ahora** porque añade celdas casi siempre vacías (la mayoría del tiempo de juego Mario está lejos del centro de aggro) y 2000 ya cubre ~12 alturas de Mario, que es amplio. Dejamos los cortes como constantes en la cabecera; si durante el entrenamiento se observa que el agente no reacciona hasta que el Goomba está muy encima, se sube a 3000 con un solo cambio de `#define` y recompilar.

### D5 — Lista blanca de 4 tipos, Bob-omb rosa en lista negra explícita

**Elegido.** Tipos: `0 = Goomba (bhvGoomba)`, `1 = Bob-omb negro (bhvBobomb)`, `2 = Chain Chomp (bhvChainChomp)`, `3 = King Bob-omb (bhvKingBobomb)`.

Lista negra explícita (aunque la lista blanca ya los excluye por omisión): `bhvBobombBuddy`, `bhvBobombBuddyOpensCannon`. Se mantiene explícita por dos motivos:

1. **Legibilidad**: deja escrito en el código que "ignorar al Bob-omb rosa" es una decisión intencional, no un olvido.
2. **Seguridad**: si alguien amplía la lista blanca más adelante con un behavior que accidentalmente también capturara al rosa, la lista negra sigue filtrándolo.

`bhvGoombaTripletSpawner` queda fuera por omisión (no es un enemigo visible). Partículas (`bhvBobombFuseSmoke`, `bhvBobombAnchorMario`, `bhvBobombExplosionBubble`) también quedan fuera por omisión.

### D6 — Una sola pasada por los objetos activos

**Elegido.** Se sustituye el cuerpo de `rl_collect_enemies()` por `rl_polar_grid_build()` que recorre `OBJ_LIST_PUSHABLE`, `OBJ_LIST_GENACTOR` y `OBJ_LIST_DESTRUCTIVE`, salta inactivos, resuelve el tipo con un `switch`/map sobre el behavior, descarta si está fuera del radio, calcula sector/anillo e incrementa la celda. En la misma pasada se actualizan `distToNearestEnemy` (`min` con clamp al radio) y `numEnemiesInRadius` (contador global).

Alternativa (dos pasadas: una para recolectar, otra para proyectar a la rejilla) descartada: duplica el trabajo sin beneficio.

### D7 — Bump de `RL_STATE_VERSION` + sincronización Python en el mismo commit

**Elegido.** `RL_STATE_VERSION` pasa de 4 a 5 y `SHM_FMT` en `sm64_connection.py` se actualiza al mismo tiempo. El runner Python compara versiones al abrir el SHM y aborta si no coinciden.

Rationale: evita que un `make` sin rebuild del lado Python (o viceversa) interprete bytes al azar. Es el mismo mecanismo que ya tiene el proyecto para otros bumps.

### D8 — Cálculo de sector angular

**Elegido.** Fórmula estable en coordenadas del juego:

```
dx = enemy.x - mario.x
dz = enemy.z - mario.z
dist = sqrt(dx*dx + dz*dz)             // XZ, no Y
if (dist >= RADIUS_MAX) continue;

// Ángulo en el sistema del juego (atan2s devuelve s16, 0 = +Z, horario)
s16 angleWorld = atan2s(dz, dx);
s16 angleRel   = angleWorld - gMarioState->faceAngle[1];
// Normalizar a [0, 65536) y partir en 8 bins
u16 angleU     = (u16) angleRel;
u32 sector     = ((u32) angleU * SECTORS) / 65536;   // 0..SECTORS-1

// Anillo por búsqueda lineal sobre los cortes (sólo 3 comparaciones)
u32 ring = (dist < 500.f) ? 0 : (dist < 1000.f) ? 1 : 2;
```

Usamos `atan2s` (ya disponible en el motor) para mantenerse en aritmética entera coherente con el resto del motor, y evitamos usar `oAngleToMario` del propio objeto (es scratch con centinelas). La convención "sector 0 = delante" queda asegurada porque la referencia angular del motor con `faceAngle[1]` = 0 apunta en +Z y `angleRel = 0` cae en el primer bin.

## Risks / Trade-offs

- **[Resolución angular grosera en el borde entre sectores]** → el conteo de un enemigo cambia bruscamente de sector cuando Mario rota ligeramente. **Mitigación**: con 45° por sector el salto solo ocurre cuando el enemigo está casi a 22.5° del borde; el agente puede aprender a tolerarlo. Si molesta, subir a 12 sectores es un cambio de una línea en la cabecera.
- **[`numEnemiesInRadius` cae cuando un enemigo sale del radio sin morir]** → la reward por "bajada de contador" podría recompensar alejarse en vez de matar. **Mitigación**: el shaping final debe combinarlo con otra señal (por ejemplo, "disminuye solo si Mario estaba cerca del enemigo"). Documentar la limitación para quien afine la reward; no es responsabilidad de esta change resolverla.
- **[Radio de 2000 recorta la cola del aggro de Goomba (3000)]** → el agente puede no "ver" a un Goomba que ya está decidiendo perseguirle. **Mitigación**: constantes centralizadas en una cabecera; cambiar `RING_OUTER` a 3000 es trivial.
- **[Breaking change: checkpoints RL anteriores inservibles]** → cualquier política previamente entrenada deja de ser compatible. **Mitigación**: entrar en producción antes de tener un entrenamiento largo valioso; comunicar en el commit y en el PR.
- **[Overflow del conteo]** → `uint32` por celda es más que suficiente para los ~15 enemigos máximos de BoB; sin riesgo real.
- **[Coste de la pasada]** → recorrer 3 listas de objetos cada frame ya se hace; añadir el cálculo polar son unas pocas operaciones por objeto. Sin impacto medible esperado.

## Migration Plan

1. Rama de trabajo sobre `ST-84_Radio`.
2. Implementar el lado C (`rl_polar_grid.{c,h}`, cambios en `rl_state.h` / `rl_state.c`, bump de `RL_STATE_VERSION`).
3. Implementar el lado Python en el mismo commit (`sm64_connection.py`: `SHM_FMT`, campos, helper `polar_grid(state)`, chequeo de versión).
4. Actualizar el `observation_space` del env Gymnasium y cualquier logger/TensorBoard que leyese `enemies`.
5. `make version=us` limpio; correr una sesión corta de entrenamiento como smoke test.
6. PR a `master`, sin fallback.

Rollback: revertir el commit. Al ser una sola unidad atómica (C+Python juntos), no hay estado intermedio incompatible.

## Open Questions

- ¿La fase final de reward shaping (bonus al matar, penalización por tiempo sin enemigo cerca) entra en este mismo ticket o se abre una historia aparte después del smoke test? Decisión del usuario; no afecta a la forma del observation space.
