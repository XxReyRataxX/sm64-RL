#ifndef RL_STATE_H
#define RL_STATE_H

// -----------------------------------------------------------------------------
// rl_state — Exportación del estado interno del juego a memoria compartida POSIX
// para el entorno de Reinforcement Learning (Gymnasium) en Python.
//
// Se usan tipos de ancho fijo (<stdint.h>) en lugar de los aliases del codebase
// (s8/s16/f32) porque el layout del struct forma parte del ABI que Python lee
// vía `struct`/`mmap`. No reordenar ni insertar campos sin bumpear RL_STATE_VERSION.
//
// ESTADO TRANSITORIO DE CARGA — NO ES UN CASO RARO: en Bob-omb Battlefield el
// nivel tarda unos ~169 frames en cargar, y durante todos ellos Mario todavía no
// existe. `inLevel` es la bandera que dice si te puedes creer el resto del
// struct: hasta que valga 1, ignora los demás campos. Los campos crudos (`pos`,
// `health`, `action`…) son un espejo honesto de `gMarioState` y durante la carga
// valen 0 de verdad: no están "mal", es que Mario aún no ha nacido.
// -----------------------------------------------------------------------------

#include <stdint.h>

#include "rl_polar_grid.h"

#define RL_STATE_MAGIC   0x534D3634u  // 'S','M','6','4'
#define RL_STATE_VERSION 5u

// Nombres de los objetos POSIX (se les concatena el <name> pasado por CLI).
#define RL_SHM_PREFIX        "/sm64_state_"
#define RL_STATE_SEM_PREFIX  "/sm64_state_"
#define RL_ACTION_SEM_PREFIX "/sm64_action_"

// -----------------------------------------------------------------------------
// Enemigos observables: rejilla polar (sustituye al array RLEnemy[16]).
//
// Las dimensiones, el enum de tipos y el constructor viven en rl_polar_grid.h
// (incluido arriba). La rejilla es un tensor [SECTORS][RINGS][TYPES] de conteos
// por celda, rotado por el yaw de Mario (sector 0 = delante). Ver rl_polar_grid.h.
// -----------------------------------------------------------------------------

struct RLStateShm {
    uint32_t magic;          // RL_STATE_MAGIC
    uint32_t version;        // RL_STATE_VERSION
    uint32_t frame;          // gGlobalTimer

    float    pos[3];         // gMarioState->pos
    float    vel[3];         // gMarioState->vel
    float    forwardVel;     // gMarioState->forwardVel
    int32_t  faceAngle[3];   // gMarioState->faceAngle (s16 -> int32_t)

    uint32_t action;
    uint32_t prevAction;
    uint32_t actionState;
    uint32_t actionTimer;

    int32_t  numCoins;
    int32_t  health;

    int32_t  floorAngle;

    uint32_t flags;
    uint32_t input;

    // --- Banderas derivadas ---
    // CONTRATO: `inLevel` dice si te puedes creer el resto de los derivados.
    // Los otros tres solo son validos cuando inLevel != 0; fuera del nivel valen
    // 0 por construccion (estan guardados por inLevel en rl_state_publish()).
    uint8_t  isDead;         // derivado: inLevel && (health < 0x100 || action en set de muerte)
    uint8_t  starCollected;  // derivado: inLevel && action en set de star dance
    uint8_t  inLevel;        // derivado: nivel cargado y Mario instanciado
    uint8_t  inAir;          // derivado: inLevel && action & ACT_FLAG_AIR (0x00000800)
    // sin _pad: los 4 uint8_t cubren exactamente 4 bytes, alineado a uint32_t

    // --- Enemigos: rejilla polar (final del bloque de datos juego -> Python) ---
    // polarGrid[sector][anillo][tipo] = conteo de enemigos de la lista blanca en
    // esa celda, con el sector rotado por el yaw de Mario (sector 0 = delante).
    // distToNearestEnemy = distancia XZ al enemigo mas cercano dentro del radio
    // (RL_POLAR_RADIUS_MAX si no hay ninguno); numEnemiesInRadius = total dentro
    // del radio. Guardados por inLevel: fuera del nivel la rejilla va a cero,
    // distToNearestEnemy = RL_POLAR_RADIUS_MAX y numEnemiesInRadius = 0.
    uint32_t polarGrid[RL_POLAR_SECTORS][RL_POLAR_RINGS][RL_POLAR_TYPES];
    float    distToNearestEnemy;
    uint32_t numEnemiesInRadius;

    // --- Metadatos del frame skip (hold) ---
    // Describen CUANTO avanzo el juego y POR QUE se publico este frame. Con la
    // feature apagada el juego publica cada frame: framesHeld = 1,
    // publishReason = RL_PUB_DISABLED y healthMin = health del frame actual.
    // Guardados por inLevel igual que el resto de derivados: fuera del nivel
    // healthMin vale 0 (espejo honesto de health, que tambien vale 0).
    // INVARIANTE: framesHeld >= 1 SIEMPRE. Python puede dividir por el sin
    // comprobar nada.
    uint32_t framesHeld;     // frames avanzados desde la publicacion anterior
    uint32_t publishReason;  // bitmask RL_PUB_*: por que se publico ESTE frame
    int32_t  healthMin;      // minimo de `health` visto durante el hold

    // --- Sincronización para step(): Python escribe aquí ---
    // Se mantiene como ULTIMO campo del struct a proposito: es el unico campo
    // que escribe Python, y asi ACTIONBITS_OFFSET == sizeof(struct) - 4.
    uint32_t actionBits;     // bitmask de la acción que Python quiere ejecutar
};

// -----------------------------------------------------------------------------
// Codificación de `actionBits` (escrito por Python, leído por el juego)
//
//   bits  0..15 : botones N64 crudos (valores CONT_* / A_BUTTON, B_BUTTON, ...)
//   bits 16..23 : stick_x  como int8  (-80..80)
//   bits 24..31 : stick_y  como int8  (-80..80)
// -----------------------------------------------------------------------------
// -----------------------------------------------------------------------------
// Bitmask de `publishReason`: por que el juego dejo de mantener la accion y
// publico este frame. Es un bitmask, no un enum: varias razones pueden darse en
// el mismo frame (p.ej. DEAD + MAXHOLD).
// -----------------------------------------------------------------------------
#define RL_PUB_DECIDABLE    (1u << 0)  // Mario esta en un estado en que decidir importa
#define RL_PUB_DEAD         (1u << 1)  // isDead paso a 1 durante el hold
#define RL_PUB_STAR         (1u << 2)  // starCollected paso a 1 durante el hold
#define RL_PUB_NOT_IN_LEVEL (1u << 3)  // inLevel paso a 0 (carga / salida de area)
#define RL_PUB_MAXHOLD      (1u << 4)  // se agoto el limite de frames del hold
#define RL_PUB_DISABLED     (1u << 5)  // frame skip apagado: se publica cada frame
#define RL_PUB_AIR_GAP      (1u << 6)  // hueco de decision en el aire (--air-hold N)

#define RL_ACTION_BUTTONS(bits) ((uint16_t)((bits) & 0xFFFFu))
#define RL_ACTION_STICK_X(bits) ((int8_t)(((bits) >> 16) & 0xFFu))
#define RL_ACTION_STICK_Y(bits) ((int8_t)(((bits) >> 24) & 0xFFu))

// Última acción recibida de Python, ya decodificada. Un backend de controlador
// puede consumir estos globals cuando gRLActive != 0.
extern int      gRLActive;      // 1 si rl_state_init() tuvo éxito
extern int      gRLSyncActive;  // 1 si además está en modo semáforos (--state-sync)
extern uint32_t gRLActionBits;
extern uint16_t gRLButtons;
extern int8_t   gRLStickX;
extern int8_t   gRLStickY;

// --- Configuración del frame skip (hold) -------------------------------------
// gRLHoldUntilDecidable (--hold-until-decidable): si es 1, el juego NO publica
// cada frame; mantiene la ultima accion recibida y solo publica cuando
// rl_hold_reason() devuelve != 0. Default 0 (apagado => comportamiento clasico).
// Requiere modo --state-sync: sin semaforos el hold se ignora (ver rl_state.c),
// porque esconderia frames a un lector que hace polling.
// gRLMaxHold (--max-hold N): tope duro de frames por hold, clamp 1..600.
// Con 1 el hold nunca aguanta (equivale a publicar cada frame).
// gRLAirHold (--air-hold N): "hueco de decision en el aire". Mientras Mario
// este en un estado aereo (ACT_FLAG_AIR) y no decidible, se publica cada N
// frames en vez de aguantar hasta aterrizar, para que el agente pueda ejecutar
// dive / ground pound / patada aerea (B / Z / A durante ACT_JUMP). Default 4.
// Con 0 el hueco queda DESACTIVADO (se aguanta hasta aterrizar, comportamiento
// anterior). Clamp 0..600. Si --air-hold > --max-hold gana el mas restrictivo
// (maxHold), porque ambos terminos se OR-ean en rl_hold_reason().
extern int      gRLHoldUntilDecidable;
extern uint32_t gRLMaxHold;
extern uint32_t gRLAirHold;

// Abre/crea la shm `/sm64_state_<name>`. Si sync_mode != 0 abre además los
// semáforos `/sm64_state_<name>` y `/sm64_action_<name>`. Registra atexit().
// Devuelve 0 en éxito, -1 en error (el juego sigue corriendo sin export).
int  rl_state_init(const char *name, int sync_mode);

// Publica el estado actual en la shm. En modo sync: sem_post(state) y luego
// sem_wait(action), aplicando `actionBits` a los globals gRL*.
// Publica SIEMPRE, con publishReason = RL_PUB_DISABLED. Se mantiene publica por
// compatibilidad; el game loop usa rl_state_tick().
void rl_state_publish(void);

// Hook por frame del game loop (sustituye a rl_state_publish()). Acumula el
// minimo de health, incrementa el contador del hold y decide: si
// rl_hold_reason() devuelve 0 AGUANTA (return inmediato, sin tocar los
// semaforos: 0 sem_post y 0 sem_wait, para que el handshake siga siendo
// estrictamente alterno); si devuelve != 0 publica con esa razon.
void rl_state_tick(void);

// Devuelve el bitmask RL_PUB_* de razones para publicar ESTE frame, o 0 para
// seguir aguantando la accion. Expuesta para poder sondearla/testearla.
//
// PRECONDICION: el contador interno de frames del hold ya tiene que incluir el
// frame en curso, es decir que hay que llamarla DESPUES del incremento que hace
// rl_state_tick(). Llamarla antes desplaza el tope de --max-hold en un frame.
uint32_t rl_hold_reason(void);

// munmap + shm_unlink (+ sem_close/sem_unlink en modo sync). Idempotente.
void rl_state_shutdown(void);

#endif // RL_STATE_H
