# rl-enemy-polar-grid Specification

## Purpose

Define cómo se construye y expone la rejilla polar de enemigos alrededor de Mario en el estado RL compartido: dimensiones, rotación, filtrado por tipo, mapeo a sector/anillo y escalares auxiliares que consumen el entorno Gymnasium y la reward.

## Requirements

### Requirement: Rejilla polar como tensor de forma fija

El estado RL compartido SHALL exponer un tensor de rejilla polar de forma fija `(SECTORS=8, RINGS=3, TYPES=4)` de valores enteros no negativos, donde cada celda contiene el conteo de enemigos del tipo correspondiente cuyo centro cae dentro de ese sector y anillo. La forma MUST ser constante entre frames, episodios y niveles; no depende del número de enemigos presentes.

#### Scenario: Escena sin enemigos

- **WHEN** no hay ningún objeto activo cuyo behavior esté en la lista blanca de enemigos
- **THEN** cada celda del tensor es 0 y la forma sigue siendo `(8, 3, 4)`

#### Scenario: Tres enemigos en celdas distintas

- **GIVEN** un Goomba a 300u delante de Mario, un Bob-omb negro a 700u a su izquierda y un Chain Chomp a 1500u detrás
- **WHEN** se construye la rejilla del frame
- **THEN** la celda `(sector=delante, anillo=cerca, tipo=Goomba)` vale 1, `(izquierda, medio, Bob-omb)` vale 1, `(detrás, lejos, ChainChomp)` vale 1 y el resto son 0

### Requirement: Rotación por el yaw de Mario

La asignación de un enemigo a un sector SHALL ser relativa al `faceAngle[1]` (yaw) de Mario, de forma que el sector 0 corresponda siempre a "delante de Mario" y los sectores crezcan en sentido horario visto desde arriba. La rotación MUST aplicarse en el lado C antes de publicar el estado.

#### Scenario: Mario gira sobre sí mismo

- **GIVEN** un Goomba fijo en el mundo delante de Mario (sector 0)
- **WHEN** Mario rota su `faceAngle[1]` 180° sin que el Goomba se mueva
- **THEN** el Goomba pasa a estar en el sector correspondiente a "detrás" y la celda del sector 0 vuelve a 0

### Requirement: Cortes de anillos y radio máximo

Los anillos SHALL dividirse por distancia euclídea en el plano XZ a Mario con cortes fijos `[0, 500, 1000, 2000]` unidades SM64 (anillo 0: `[0, 500)`, anillo 1: `[500, 1000)`, anillo 2: `[1000, 2000)`). Los enemigos con distancia mayor o igual a 2000 unidades MUST no contabilizarse en la rejilla ni en los escalares auxiliares.

#### Scenario: Enemigo exactamente en un corte de anillo

- **WHEN** un enemigo está a distancia 500.0 exacta a Mario
- **THEN** cuenta en el anillo 1 (`[500, 1000)`), no en el anillo 0

#### Scenario: Enemigo fuera del radio máximo

- **WHEN** un enemigo está a 2500 unidades de Mario
- **THEN** no incrementa ninguna celda del tensor y no cuenta en `numEnemiesInRadius` ni afecta a `distToNearestEnemy`

### Requirement: Lista blanca y negra de behaviors en Bob-omb Battlefield

El constructor de la rejilla SHALL incluir únicamente objetos activos cuyo behavior pertenezca a la lista blanca `{ bhvGoomba → tipo 0, bhvBobomb → tipo 1, bhvChainChomp → tipo 2, bhvKingBobomb → tipo 3 }`. Los Bob-omb rosa (`bhvBobombBuddy`, `bhvBobombBuddyOpensCannon`) MUST aparecer en una lista negra explícita; cualquier otro behavior (spawners, partículas, items, NPCs, Koopa the Quick) queda fuera por no estar en la lista blanca.

#### Scenario: Bob-omb rosa cerca de Mario

- **GIVEN** un `bhvBobombBuddy` a 200 unidades de Mario
- **WHEN** se construye la rejilla del frame
- **THEN** ninguna celda se incrementa por el Bob-omb rosa y `numEnemiesInRadius` no lo cuenta

#### Scenario: Spawner invisible de Goombas

- **GIVEN** un `bhvGoombaTripletSpawner` dentro del radio pero ningún `bhvGoomba` todavía
- **WHEN** se construye la rejilla del frame
- **THEN** el spawner no se cuenta; solo cuentan los `bhvGoomba` reales cuando aparecen

### Requirement: Objetos inactivos ignorados

El constructor SHALL saltar cualquier objeto cuyo `activeFlags` indique `ACTIVE_FLAG_DEACTIVATED` o equivalente a "no activo en el frame actual".

#### Scenario: Goomba derrotado en el mismo frame

- **GIVEN** un Goomba que acaba de ser derrotado y tiene `activeFlags == ACTIVE_FLAG_DEACTIVATED`
- **WHEN** se construye la rejilla del frame
- **THEN** ese Goomba no cuenta en el tensor ni en los escalares

### Requirement: Escalares auxiliares para reward shaping

El estado RL compartido SHALL exponer además dos escalares derivados de la misma pasada: `distToNearestEnemy` (float, distancia euclídea XZ al enemigo activo más cercano de la lista blanca; igual al radio máximo `2000.0` cuando no hay ninguno dentro del radio) y `numEnemiesInRadius` (uint32, número total de enemigos de la lista blanca dentro del radio máximo).

#### Scenario: Radio vacío

- **WHEN** no hay ningún enemigo de la lista blanca dentro de 2000 unidades
- **THEN** `distToNearestEnemy == 2000.0` y `numEnemiesInRadius == 0`

#### Scenario: Caída del número de enemigos entre frames

- **GIVEN** `numEnemiesInRadius == 3` en el frame N y un enemigo es derrotado antes del frame N+1
- **WHEN** se publica el estado del frame N+1
- **THEN** `numEnemiesInRadius` del frame N+1 vale 2

### Requirement: Versionado del layout SHM

El layout del estado RL compartido SHALL incluir una constante `RL_STATE_VERSION` en el lado C y MUST incrementarse en el mismo commit en que entre esta rejilla. El lector Python (`SHM_FMT` en `gymnasium_env/envs/sm64_connection.py`) MUST actualizarse al mismo tiempo para que no se puedan mezclar binarios C y lectores Python incompatibles.

#### Scenario: Binario C y lector Python de versiones distintas

- **GIVEN** un binario SM64 compilado con `RL_STATE_VERSION` previo (array `RLEnemy`) y un `sm64_connection.py` ya actualizado a la rejilla polar
- **WHEN** el entorno Gymnasium lee el buffer SHM y compara versiones
- **THEN** el entorno MUST abortar con un error claro de versión en vez de interpretar bytes al azar

### Requirement: Eliminación del array RLEnemy previo

El struct SHM SHALL eliminar los campos `numEnemies` y `enemies[RL_MAX_ENEMIES]` y el entorno Gymnasium MUST dejar de exponer la clave `enemies` en su `observation_space`. No se mantiene fallback al array antiguo. Esta eliminación es **BREAKING** respecto a checkpoints y scripts que leyesen esos campos.

#### Scenario: Script antiguo pide enemy_slots

- **WHEN** un script llama a `enemy_slots(state)` sobre un estado publicado con la nueva versión
- **THEN** la llamada falla con un error de atributo o de versión, no devuelve una lista vacía silenciosamente
