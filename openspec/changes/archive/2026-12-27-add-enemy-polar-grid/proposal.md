# Proposal

## Why

Hoy el `observation_space` del entorno Gymnasium expone los 16 enemigos más cercanos como un array `RLEnemy[16]` con posiciones absolutas, distancia y ángulo relativo a Mario (ver `src/pc/rl_state.h` y `gymnasium_env/envs/sm64_connection.py`). Esa representación tiene dos problemas para entrenar una política en Bob-omb Battlefield (ST-84, nivel 1-1):

- El tamaño del vector depende del contenido de la escena y obliga a la red a ordenar enemigos por distancia y a inferir la noción de "a mi izquierda" / "delante de mí" a partir de coordenadas absolutas.
- Dificulta modelar reward shaping del tipo "penaliza tiempo sin enemigos cerca" o "premia haber matado al enemigo más próximo", porque no hay una señal espacial resumida y estable.

La reunión con Xavi concluyó que una **rejilla polar centrada en Mario y rotada por su yaw** es una forma más adecuada: tamaño fijo, invariante al número de enemigos del nivel, e información espacial ya "masticada" para la red.

## What Changes

- **BREAKING**: se sustituye el array `RLEnemy enemies[RL_MAX_ENEMIES]` del estado RL compartido por un **tensor de rejilla polar** de forma `(sectores, anillos, tipos)` = `(8, 3, 4)`, con **conteo entero** de enemigos por celda.
- El tensor va **rotado por el `faceAngle[1]` de Mario**: el sector 0 corresponde siempre a "delante de Mario".
- Se añaden dos escalares auxiliares al estado compartido: `distToNearestEnemy` (float, clamp al radio máximo) y `numEnemiesInRadius` (uint32).
- Se eliminan del struct SHM los campos `numEnemies` y `enemies[16]` (28 bytes × 16 slots), que dejan de leerse en Python.
- Tipos de enemigo distinguidos en la rejilla (T=4): Goomba, Bob-omb negro, Chain Chomp, King Bob-omb. Los Bob-omb rosa (NPC amistoso) **se ignoran** explícitamente en el filtro C; el resto de objetos del mundo no cuentan.
- Dimensiones fijas en una cabecera C compartida: 8 sectores (45° cada uno), 3 anillos con cortes a 500 / 1000 / 2000 unidades SM64; fuera de 2000 unidades, el enemigo no se contabiliza.
- El entorno Gymnasium pasa a exponer la rejilla como `Box` (o `MultiDiscrete`) en el observation space, documentando la convención sector-anillo.
- Se actualiza la reward: señales negativas pequeñas por tick sin enemigos en radio y bonus al bajar `numEnemiesInRadius` (enemigo neutralizado). El shaping concreto se cierra en `design.md`.

## Capabilities

### New Capabilities
- `rl-enemy-polar-grid`: cómo se construye, mantiene y expone la rejilla polar de enemigos en el estado RL compartido (dimensiones, rotación, filtros de tipo, mapeo a sector/anillo, semántica del conteo y de los escalares auxiliares).

### Modified Capabilities
<!-- Vacío: el entorno Gymnasium no tiene todavía un spec propio en openspec/specs/ (es un proyecto recién inicializado en OpenSpec). La forma del observation_space queda cubierta por la nueva capability rl-enemy-polar-grid. -->

## Impact

- **C (SM64 PC port)**:
  - `src/pc/rl_state.h`: nueva struct `RLPolarGrid` (tensor plano `uint32[8][3][4]`) + campos `distToNearestEnemy`, `numEnemiesInRadius`. Eliminación de `RLEnemy`, `RL_MAX_ENEMIES` y campo `enemies[]`.
  - Nuevo módulo `src/pc/rl_polar_grid.{c,h}` con constantes de dimensionado, mapa behavior→tipo (incluyendo lista blanca y Bob-omb rosa en lista negra explícita) y función `rl_polar_grid_build(gMarioState, out)`.
  - Punto de actualización del estado RL (la función que ya rellena el struct SHM cada frame) pasa a llamar al constructor de la rejilla.
- **Puente C↔Python (shm POSIX, no C↔Java)**: el launcher Java solo lanza el runner Python; el estado RL viaja de C a Python por memoria compartida con layout ABI versionado (`RL_STATE_VERSION` en `src/pc/rl_state.h`). Esta change **requiere bump de `RL_STATE_VERSION`** y sincronizar `SHM_FMT` en `gymnasium_env/envs/sm64_connection.py` en el mismo commit.
- **Python (`gymnasium_env/envs/sm64_connection.py`)**: `SHM_FMT`, lista de campos, helpers (`enemy_slots` desaparece, llega `polar_grid(state)` que devuelve un `np.ndarray` con forma `(8,3,4)`). El `observation_space` del env Gymnasium cambia de dict con `enemies` a dict con `polar_grid` + `distToNearestEnemy` + `numEnemiesInRadius`.
- **Entrenamiento**: la política debe reentrenarse desde cero; checkpoints anteriores dejan de ser compatibles (BREAKING). No se mantiene fallback al array antiguo: sustitución directa.
- **Jira / scope**: todo entra en ST-84 sin historias hijas.
