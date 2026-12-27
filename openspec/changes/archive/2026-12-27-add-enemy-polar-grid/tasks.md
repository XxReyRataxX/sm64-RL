# Tasks

## 1. Cabecera compartida y constantes

- [x] 1.1 Crear `src/pc/rl_polar_grid.h` con `#define RL_POLAR_SECTORS 8`, `RL_POLAR_RINGS 3`, `RL_POLAR_TYPES 4`, `RL_POLAR_RADIUS_MAX 2000.0f` y los cortes de anillo `RL_POLAR_RING_INNER 500.0f` / `RL_POLAR_RING_MID 1000.0f`; declarar el enum `RLEnemyType { RL_ENEMY_GOOMBA = 0, RL_ENEMY_BOBOMB, RL_ENEMY_CHAIN_CHOMP, RL_ENEMY_KING_BOBOMB }` y el prototipo `void rl_polar_grid_build(const struct MarioState *m, uint32_t out_grid[RL_POLAR_SECTORS][RL_POLAR_RINGS][RL_POLAR_TYPES], float *out_dist_nearest, uint32_t *out_num_in_radius);`. Verificar con `make version=us` que la cabecera compila sin warnings en el módulo que la incluya.

## 2. Lado C — constructor de la rejilla

- [x] 2.1 Implementar `rl_polar_grid_build()` en `src/pc/rl_polar_grid.c`: itera `OBJ_LIST_PUSHABLE`, `OBJ_LIST_GENACTOR`, `OBJ_LIST_DESTRUCTIVE` con el patrón centinela de `unload_deactivated_objects_in_list()`, salta `ACTIVE_FLAG_DEACTIVATED`, filtra lista blanca con `obj_has_behavior` (Goomba, Bob-omb, Chain Chomp, King Bob-omb) y lista negra explícita (`bhvBobombBuddy`, `bhvBobombBuddyOpensCannon`), calcula `dx`, `dz`, `dist = sqrtf(dx*dx+dz*dz)` en XZ, descarta `dist >= RL_POLAR_RADIUS_MAX`, calcula `sector` con `atan2s` + resta de `m->faceAngle[1]` y `ring` con los dos cortes, incrementa la celda, actualiza `*out_dist_nearest = fminf(*out_dist_nearest, dist)` y `(*out_num_in_radius)++`. Inicializar `out_grid` a ceros y `*out_dist_nearest = RL_POLAR_RADIUS_MAX` al entrar. Verificar con un test manual mínimo (ver 4.1).

- [x] 2.2 En `src/pc/rl_state.h`: eliminar `RL_MAX_ENEMIES`, el typedef `RLEnemy` y el campo `enemies[]` / `numEnemies` del struct SHM; añadir campos `uint32_t polarGrid[RL_POLAR_SECTORS][RL_POLAR_RINGS][RL_POLAR_TYPES]`, `float distToNearestEnemy`, `uint32_t numEnemiesInRadius`; subir `RL_STATE_VERSION` de 4 a 5. Verificar con `make version=us` que compila sin referencias colgantes.

- [x] 2.3 En `src/pc/rl_state.c`: borrar `rl_collect_enemies()` y `rl_enemy_type_of()` (o reutilizar el mapa behavior→tipo dentro del nuevo módulo), y en `rl_publish()` llamar a `rl_polar_grid_build()` sobre los campos nuevos del struct SHM. Verificar con `make version=us` que el binario arranca y `rl_state_tick()` no peta en el primer frame del nivel 9.

## 3. Lado Python — lector y observation space

- [x] 3.1 En `gymnasium_env/envs/sm64_connection.py`: actualizar `SHM_FMT` sustituyendo `'I' + ENEMY_FMT * RL_MAX_ENEMIES` por `f'{8*3*4}I' + 'fI'` (polar grid + `distToNearestEnemy` + `numEnemiesInRadius`), actualizar `_FIELDS` en consecuencia, borrar `RL_MAX_ENEMIES`, `ENEMY_FMT`, `ENEMY_SIZE`, `ENEMY_TYPE_*`, `_ENEMY_SUBFIELDS` y `enemy_slots()`, y añadir `polar_grid(state)` que devuelva un `np.ndarray` con forma `(8, 3, 4)` y dtype `uint32`. Verificar con `python -c "from gymnasium_env.envs.sm64_connection import SHM_FMT; import struct; print(struct.calcsize('<'+SHM_FMT))"` y comparando el tamaño con `sizeof(struct RLState)` del binario (impresión temporal al arrancar).

- [x] 3.2 En el env Gymnasium (archivo del `SM64Env` dentro de `gymnasium_env/envs/`): reemplazar en `observation_space` la clave `enemies` por `polar_grid` (`Box(low=0, high=2**31-1, shape=(8,3,4), dtype=np.uint32)`), `dist_to_nearest_enemy` (`Box(0.0, 2000.0, shape=(), dtype=np.float32)`) y `num_enemies_in_radius` (`Box(0, 2**31-1, shape=(), dtype=np.uint32)`); ajustar `reset()` y `step()` para construir el dict con esas claves. Verificar con `env.reset(); print(obs.keys(), obs['polar_grid'].shape)` dentro de un REPL.

- [x] 3.3 Añadir chequeo de versión al abrir el SHM: leer la cabecera, comparar con `RL_STATE_VERSION_EXPECTED = 5` definido en Python, y lanzar `RuntimeError` con mensaje claro si no coincide. Verificar modificando temporalmente el valor esperado y comprobando que el error se dispara en `env.reset()`.

## 4. Verificación integrada

- [x] 4.1 Test manual C: con un binario de debug, imprimir la rejilla por stderr durante 5 frames tras `rl_state_tick()` en un escenario con un Goomba colocado vía `--enemy goomba,0,X,Z` a (300, delante de Mario) y Mario mirando a +Z; verificar que `grid[0][0][0] == 1` y que al rotar Mario 180° pasa a `grid[4][0][0] == 1`. Quitar el print antes del commit.

- [x] 4.2 Smoke test Python end-to-end: `python -m gymnasium_env.runner --level 9 --speed 1.0 --enemy bobomb,0,X,Z` y registrar durante un episodio corto que `obs['polar_grid']` cambia conforme Mario se mueve y que `dist_to_nearest_enemy` baja al acercarse al Bob-omb. Validar que los limpiadores del `enemies` antiguo ya no aparecen en los logs.

- [x] 4.3 Actualizar cualquier consumidor residual (TensorBoard, loggers, scripts de debug en `gymnasium_env/envs/killer.py` si lee enemigos) para que no referencien ya `enemies`/`enemy_slots`. Verificar con `grep -rniE "enem(y|ies)|RLEnemy|ENEMY_TYPE_" gymnasium_env/ src/pc/rl_state.*` y confirmar que solo quedan referencias intencionadas (lista blanca, nombres de tipo, docs).

## Workflow follow-up

- Decidir con el usuario si el reward shaping concreto (bonus al matar, penalización por tiempo sin enemigo cerca) entra en este mismo ticket ST-84 o se abre historia aparte tras el smoke test (ver `design.md` → *Open Questions*).
- Archivar la change OpenSpec (`openspec archive add-enemy-polar-grid`) cuando el PR esté mergeado y el smoke test validado.
