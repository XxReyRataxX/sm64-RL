# Funcionamiento global — sm64-RL

Diagrama del flujo completo: desde la UI Java hasta el ciclo frame a frame de semáforos entre el juego C y el agente Python.

```mermaid
flowchart TD

  subgraph JAVA["Java — LevelSelector / GameLauncher"]
    J1["drag marcador en mapa"]
    J2["mutableOverrides.put(ovKey, EnemyOverride)"]
    J3["appendEnemyArgs → --enemy TYPE,IDX,X,Z"]
    J1 --> J2 --> J3
  end

  J3 -->|Python runner lanza proceso| C0

  subgraph CINIT["C — inicio del proceso"]
    C0["main: parsea --state-shm, --state-sync, --enemy"]
    C1["enemy_override_parse → gEnemyOverrides[]"]
    C2["rl_state_init: shm_open + mmap + sem_open\nescribe magic al final"]
    C0 --> C1 --> C2
  end

  C2 -->|nivel carga| C3

  subgraph CSPAWN["C — carga del área"]
    C3["spawn_macro_objects"]
    C4["enemy_override_find(kind, slot)\nfind_floor → parcha macroObject"]
    C5["spawn_objects_from_info\nkoopa: parcha startPos"]
    C3 --> C4 --> C5
  end

  C5 -->|objetos en mundo| LOOP

  subgraph CFRAME["C — produce_one_frame  ·  por frame"]
    LOOP["game_loop_one_iteration\nfísica · comportamientos · IA"]
    COL["rl_collect_enemies\n16 más cercanos ordenados por dist"]
    PUB["escribe RLStateShm completo\nRL_FENCE()"]
    POST["sem_post(state_sem)\ndespierta a Python"]
    WAIT["sem_wait(action_sem)\n— BLOQUEADO —"]
    LEE["lee actionBits → gRLButtons/StickX/StickY"]
    LOOP --> COL --> PUB --> POST --> WAIT --> LEE --> LOOP
  end

  POST -->|desbloquea| PY1

  subgraph PYTHON["Python — SM64Connection · env.step"]
    PY1["wait_state: sem_wait(state_sem)"]
    PY2["read_state(buf): struct.unpack SHM_FMT\ndict con pos, vel, enemies, flags..."]
    PY3["env.step: observación → política → acción"]
    PY4["send_action: escribe actionBits\nsem_post(action_sem)"]
    PY1 --> PY2 --> PY3 --> PY4
  end

  PY4 -->|desbloquea C| WAIT
```

## Archivos de referencia

| Nodo del diagrama | Archivo | Líneas clave |
|---|---|---|
| `drag marcador en mapa` | `java/LevelSelector.java` | `onEnemyDragged()` ~L1250 |
| `appendEnemyArgs` | `java/GameLauncher.java` | L194–218 |
| `enemy_override_parse` | `src/pc/pc_main.c` | L108–165 |
| `rl_state_init` / `magic` | `src/pc/rl_state.c` | L235–367 |
| `spawn_macro_objects` override | `src/game/macro_special_objects.c` | L160–189 |
| `spawn_objects_from_info` koopa | `src/game/object_list_processor.c` | L490–513 |
| `game_loop_one_iteration` | `src/pc/pc_main.c` | L206–231 |
| `rl_collect_enemies` | `src/pc/rl_state.c` | L143–213 |
| `sem_post` / `sem_wait` | `src/pc/rl_state.c` | L451–468 |
| `wait_state` / `send_action` | `gymnasium_env/envs/sm64_connection.py` | L309–348 |
| `struct RLStateShm` / `RLEnemy` | `src/pc/rl_state.h` | L52–106 |
| `SHM_FMT` Python | `gymnasium_env/envs/sm64_connection.py` | L54–97 |
