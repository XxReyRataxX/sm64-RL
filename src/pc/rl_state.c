// -----------------------------------------------------------------------------
// rl_state.c — Implementación del export de estado a memoria compartida POSIX.
//
// El estado se publica entre barreras de memoria; la sincronizacion con Python la
// dan los semaforos del modo --state-sync (no hay protocolo de polling).
// -----------------------------------------------------------------------------

#include <stdint.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <semaphore.h>
#include <signal.h>

#include "sm64.h"
#include "types.h"
#include "object_fields.h"
#include "object_constants.h"
#include "behavior_data.h"

#include "game/level_update.h"
#include "game/area.h"
#include "game/game_init.h"
#include "game/object_list_processor.h"
#include "game/object_helpers.h"
#include "engine/math_util.h"

#include "rl_state.h"

// --- Guardas de ABI ----------------------------------------------------------
// El layout de la shm es un contrato con Python (SHM_FMT en
// gymnasium_env/envs/sm64_connection.py). Si alguien cambia un campo y se olvida
// del lado Python, al menos que no compile en silencio con otro tamaño.
typedef char rl_abi_check_enemy[(sizeof(struct RLEnemy) == 28) ? 1 : -1];
typedef char rl_abi_check_actionbits[
    (offsetof(struct RLStateShm, actionBits) == sizeof(struct RLStateShm) - 4) ? 1 : -1];

// --- Estado del módulo -------------------------------------------------------

int      gRLActive     = 0;
int      gRLSyncActive = 0;
uint32_t gRLActionBits = 0;
uint16_t gRLButtons    = 0;
int8_t   gRLStickX     = 0;
int8_t   gRLStickY     = 0;

// Configuracion del frame skip (parseada en pc_main.c, ver rl_state.h).
int      gRLHoldUntilDecidable = 0;
uint32_t gRLMaxHold            = 12;
// Hueco de decision en el aire: 0 = desactivado (aguantar hasta aterrizar).
uint32_t gRLAirHold            = 4;

// --- Estado del hold ---------------------------------------------------------
// sFramesHeld cuenta los frames avanzados desde la publicacion anterior,
// INCLUIDO el frame actual: rl_state_tick() lo incrementa antes de decidir, asi
// que en el momento de publicar vale >= 1 siempre (invariante del ABI).
// sHealthMinValid implementa la regla de la carga: el acumulador NO acumula
// mientras inLevel == 0 y se RESIEMBRA al cruzar inLevel de 0 a 1, para que el
// health = 0 de los ~169 frames de carga no contamine el healthMin del primer
// hold del episodio. Tambien se resiembra despues de cada publicacion.
static uint32_t sFramesHeld     = 0;
static int32_t  sHealthMin      = 0;
static int      sHealthMinValid = 0;

static struct RLStateShm *sShm        = NULL;
static int    sShmFd                  = -1;
static sem_t *sStateSem               = SEM_FAILED;
static sem_t *sActionSem              = SEM_FAILED;
static int    sSyncMode               = 0;
static int    sShutdownDone           = 0;

#define RL_NAME_MAX 96
static char sShmPath[RL_NAME_MAX];
static char sStateSemPath[RL_NAME_MAX];
static char sActionSemPath[RL_NAME_MAX];

// --- Sets de acciones derivadas ----------------------------------------------
// Se comparan contra (action & 0x1FF), el identificador de acción sin flags.

static const uint32_t sDeathActions[] = {
    0x111, 0x112, 0x113, 0x114, 0x115, 0x116, 0x117, // death actions
    0x0C4, 0x0C7,                                     // drowning / water death
    0x128, 0x12A, 0x067                               // death exit variants
};

static const uint32_t sStarActions[] = {
    0x102, 0x103, 0x107, 0x104 // star dance / fall after star grab
};

static int action_in_set(uint32_t actionId, const uint32_t *set, size_t count) {
    for (size_t i = 0; i < count; i++) {
        if (set[i] == actionId) {
            return 1;
        }
    }
    return 0;
}

// --- Predicados derivados (factorizados) -------------------------------------
// rl_state_publish() y rl_hold_reason() tienen que coincidir EXACTAMENTE en lo
// que consideran "muerto" o "estrella cogida": si el hold usara otro criterio,
// el juego podria aguantar la accion justo en el frame en que Python espera el
// fin del episodio. De ahi que los tres predicados vivan aqui y los usen ambos.

// inLevel: dice si te puedes creer el resto del struct. De los tres terminos,
// gCurrLevelNum > 0 no filtra nada en la practica (se inicializa a LEVEL_MIN);
// los que gatean de verdad son action != 0 (ACT_UNINITIALIZED == 0) y marioObj.
static int rl_in_level(const struct MarioState *m) {
    return (m != NULL && gCurrLevelNum > 0 && m->action != 0 && m->marioObj != NULL);
}

static int rl_is_dead(const struct MarioState *m) {
    const uint32_t actionId = (uint32_t)(m->action & 0x1FF);
    return ((m->health < 0x100) ||
            action_in_set(actionId, sDeathActions,
                          sizeof(sDeathActions) / sizeof(sDeathActions[0])));
}

static int rl_is_star(const struct MarioState *m) {
    const uint32_t actionId = (uint32_t)(m->action & 0x1FF);
    return action_in_set(actionId, sStarActions,
                         sizeof(sStarActions) / sizeof(sStarActions[0]));
}

// --- Recoleccion de enemigos --------------------------------------------------
//
// Se recorren solo las tres object lists donde viven los enemigos que nos
// interesan: PUSHABLE (koopas y bob-ombs empujables), GENACTOR (goombas, chain
// chomp, King Bob-omb) y DESTRUCTIVE (bob-ombs que explotan). El resto de listas
// (LEVEL, POLELIKE, SURFACE, UNIMPORTANT, PLAYER...) no contiene enemigos, asi
// que escanearlas seria coste por frame sin informacion.
//
// NO se usan oDistanceToMario / oAngleToMario: son campos de scratch que varios
// behaviors sobreescriben con valores centinela (treat_far_home_as_mario() pone
// 20000/25000 en obj_behaviors_2.c, spawn_object.c pone 19000). Se recalculan
// aqui desde las posiciones, que si son verdad siempre.

static const s32 sRLEnemyLists[] = {
    OBJ_LIST_PUSHABLE,
    OBJ_LIST_GENACTOR,
    OBJ_LIST_DESTRUCTIVE,
};

// Clasifica un objeto en un RL_ENEMY_*. Devuelve RL_ENEMY_NONE si no nos
// interesa (lo cual es el caso de la gran mayoria de objetos de las listas).
static uint8_t rl_enemy_type_of(struct Object *obj) {
    if (obj_has_behavior(obj, bhvGoomba)) {
        return RL_ENEMY_GOOMBA;
    }
    if (obj_has_behavior(obj, bhvChainChomp)) {
        return RL_ENEMY_CHAIN_CHOMP;
    }
    if (obj_has_behavior(obj, bhvKingBobomb)) {
        return RL_ENEMY_KING_BOBOMB;
    }
    if (obj_has_behavior(obj, bhvBobomb)) {
        return RL_ENEMY_BOBOMB;
    }
    if (obj_has_behavior(obj, bhvKoopa)) {
        // MISMO ORDEN DE COMPROBACION que bhv_koopa_init() (koopa.inc.c:72-81):
        // KOOPA_BP_TINY (4) se evalua ANTES del rango de Koopa the Quick, porque
        // 4 >= KOOPA_BP_KOOPA_THE_QUICK_BASE (2) tambien seria cierto y el
        // koopa diminuto de THI acabaria clasificado como el NPC de la carrera.
        if (obj->oBehParams2ndByte == KOOPA_BP_TINY) {
            return RL_ENEMY_KOOPA;
        }
        if (obj->oBehParams2ndByte >= KOOPA_BP_KOOPA_THE_QUICK_BASE) {
            return RL_ENEMY_KOOPA_THE_QUICK;
        }
        return RL_ENEMY_KOOPA;
    }
    return RL_ENEMY_NONE;
}

// Rellena sShm->numEnemies y sShm->enemies[] con los RL_MAX_ENEMIES enemigos mas
// cercanos a Mario, ordenados por distancia ascendente.
//
// Se usa insercion directa sobre un buffer de 16 en vez de "recolectar todo y
// ordenar": el coste esta acotado por diseño (no hay array temporal que pueda
// desbordarse si un area tiene decenas de enemigos) y el resultado es el mismo.
static void rl_collect_enemies(struct MarioState *m) {
    struct RLEnemy best[RL_MAX_ENEMIES];
    uint32_t count = 0;
    size_t li;

    memset(best, 0, sizeof(best));

    if (m == NULL || gObjectLists == NULL) {
        sShm->numEnemies = 0;
        memset(sShm->enemies, 0, sizeof(sShm->enemies));
        return;
    }

    for (li = 0; li < sizeof(sRLEnemyLists) / sizeof(sRLEnemyLists[0]); li++) {
        struct ObjectNode *listHead = &gObjectLists[sRLEnemyLists[li]];
        struct ObjectNode *node     = listHead->next;

        while (node != NULL && node != listHead) {
            struct Object *obj = (struct Object *) node;
            node = node->next;

            // ACTIVE_FLAG_DEACTIVATED == 0: objeto en la lista pero ya muerto,
            // pendiente de que unload_deactivated_objects_in_list() lo saque.
            if (obj->activeFlags == ACTIVE_FLAG_DEACTIVATED) {
                continue;
            }

            uint8_t type = rl_enemy_type_of(obj);
            if (type == RL_ENEMY_NONE) {
                continue;
            }

            f32 dx = (f32) m->pos[0] - obj->oPosX;
            f32 dy = (f32) m->pos[1] - obj->oPosY;
            f32 dz = (f32) m->pos[2] - obj->oPosZ;
            f32 dist = sqrtf(dx * dx + dy * dy + dz * dz);

            // Si ya tenemos 16 y este esta mas lejos que el peor, se descarta.
            if (count == RL_MAX_ENEMIES && dist >= best[RL_MAX_ENEMIES - 1].distToMario) {
                continue;
            }

            struct RLEnemy e;
            e.type        = type;
            e.active      = 1;
            e._pad[0]     = 0;
            e._pad[1]     = 0;
            e.pos[0]      = (float) obj->oPosX;
            e.pos[1]      = (float) obj->oPosY;
            e.pos[2]      = (float) obj->oPosZ;
            e.distToMario = (float) dist;
            // Angulo enemigo->Mario, relativo a la cara de Mario. El cast a s16
            // es el que hace el wrap correcto del angulo binario de N64.
            e.angleToMario = (int32_t) (s16) (atan2s(dz, dx) - m->faceAngle[1]);
            e.action       = (uint32_t) obj->oAction;

            // Insercion ordenada por distToMario ascendente.
            uint32_t slot = (count < RL_MAX_ENEMIES) ? count : RL_MAX_ENEMIES - 1;
            while (slot > 0 && best[slot - 1].distToMario > dist) {
                best[slot] = best[slot - 1];
                slot--;
            }
            best[slot] = e;
            if (count < RL_MAX_ENEMIES) {
                count++;
            }
        }
    }

    sShm->numEnemies = count;
    memcpy(sShm->enemies, best, sizeof(best));
}

// --- Barreras de memoria -----------------------------------------------------
// __sync_synchronize() es un full fence disponible en GCC/Clang sin depender de
// <stdatomic.h>, que choca con algunos shims del SDK de N64 en este codebase.
#define RL_FENCE() __sync_synchronize()

// --- Handler de señales ------------------------------------------------------
// Limpia la shm y los semáforos cuando el proceso recibe SIGTERM/SIGINT.
// rl_state_shutdown() es idempotente (sShutdownDone), así que es seguro llamarlo
// aquí aunque también esté registrado en atexit().
//
// Salimos con _exit() y no con exit(): exit() ejecutaría los atexit desde el
// contexto de la señal (reentrancia) y no es async-signal-safe. _exit() sí lo es.
static void rl_signal_handler(int sig) {
    rl_state_shutdown();
    _exit(128 + sig);
}

// --- API ---------------------------------------------------------------------

int rl_state_init(const char *name, int sync_mode) {
    if (name == NULL || name[0] == '\0') {
        fprintf(stderr, "[rl_state] nombre de shm vacio\n");
        return -1;
    }

    snprintf(sShmPath,       sizeof(sShmPath),       "%s%s", RL_SHM_PREFIX,        name);
    snprintf(sStateSemPath,  sizeof(sStateSemPath),  "%s%s", RL_STATE_SEM_PREFIX,  name);
    snprintf(sActionSemPath, sizeof(sActionSemPath), "%s%s", RL_ACTION_SEM_PREFIX, name);

    sShmFd = shm_open(sShmPath, O_CREAT | O_RDWR, 0600);
    if (sShmFd < 0) {
        fprintf(stderr, "[rl_state] shm_open(%s) fallo: %s\n", sShmPath, strerror(errno));
        return -1;
    }

    if (ftruncate(sShmFd, (off_t)sizeof(struct RLStateShm)) != 0) {
        fprintf(stderr, "[rl_state] ftruncate fallo: %s\n", strerror(errno));
        close(sShmFd);
        sShmFd = -1;
        shm_unlink(sShmPath);
        return -1;
    }

    sShm = (struct RLStateShm *)mmap(NULL, sizeof(struct RLStateShm),
                                     PROT_READ | PROT_WRITE, MAP_SHARED, sShmFd, 0);
    if (sShm == MAP_FAILED) {
        fprintf(stderr, "[rl_state] mmap fallo: %s\n", strerror(errno));
        sShm = NULL;
        close(sShmFd);
        sShmFd = -1;
        shm_unlink(sShmPath);
        return -1;
    }

    // El fd ya no es necesario una vez mapeado.
    close(sShmFd);
    sShmFd = -1;

    // magic se queda deliberadamente en 0 aqui: se publica al final del init.
    memset(sShm, 0, sizeof(struct RLStateShm));
    sShm->version = RL_STATE_VERSION;

    if (sync_mode) {
        // Arrancamos los dos semáforos a 0: el juego publica el primer estado y
        // hace post antes de esperar la primera acción.
        //
        // sem_open() con O_CREAT sobre un semáforo que YA existe ignora el valor
        // inicial (comportamiento POSIX). Si un run anterior murió por señal sin
        // limpiar, heredaríamos su contador (>0), sem_wait() no bloquearía y el
        // handshake con Python se desincronizaría en silencio. Por eso borramos
        // cualquier resto y creamos con O_EXCL: así el contador arranca a 0 de
        // forma garantizada o el init falla de forma ruidosa.
        sem_unlink(sStateSemPath);   // ENOENT es el caso normal: se ignora
        sem_unlink(sActionSemPath);

        int semErr = 0;
        sStateSem = sem_open(sStateSemPath, O_CREAT | O_EXCL, 0600, 0);
        if (sStateSem == SEM_FAILED) {
            semErr = errno;
        } else {
            sActionSem = sem_open(sActionSemPath, O_CREAT | O_EXCL, 0600, 0);
            if (sActionSem == SEM_FAILED) {
                semErr = errno;
            }
        }

        if (semErr != 0) {
            if (semErr == EEXIST) {
                // Carrera con otra instancia usando el mismo <name>. No caemos a
                // O_CREAT sin O_EXCL: sería heredar un contador desconocido.
                fprintf(stderr, "[rl_state] el nombre '%s' ya esta en uso por otra "
                                "instancia (semaforos existentes): usa otro nombre\n", name);
            } else {
                fprintf(stderr, "[rl_state] sem_open fallo: %s\n", strerror(semErr));
            }
            if (sStateSem != SEM_FAILED) {
                sem_close(sStateSem);
                sem_unlink(sStateSemPath);
                sStateSem = SEM_FAILED;
            }
            if (sActionSem != SEM_FAILED) {
                sem_close(sActionSem);
                sem_unlink(sActionSemPath);
                sActionSem = SEM_FAILED;
            }
            munmap(sShm, sizeof(struct RLStateShm));
            sShm = NULL;
            shm_unlink(sShmPath);
            return -1;
        }
        sSyncMode     = 1;
        gRLSyncActive = 1;
    }

    // -------------------------------------------------------------------------
    // (2) BARRERA DE PUBLICACION — CONTRATO CON PYTHON. NO MOVER ESTA LINEA.
    //
    // `magic` tiene que ser LA ULTIMA escritura del init. El invariante que usa
    // el lado Python para saber que puede mapear y leer la shm es:
    //
    //     magic == RL_STATE_MAGIC  =>  la shm tiene su tamaño final (ftruncate
    //                                  hecho), está inicializada (memset+version)
    //                                  y los semáforos ya existen.
    //
    // shm_open() crea el objeto con tamaño 0 antes del ftruncate, así que si
    // `magic` se escribiera antes Python podría mapear una shm truncada o
    // esperar semáforos que aún no existen. Si el init falla a mitad, `magic`
    // debe quedarse en 0: nunca lo asignes antes de este punto.
    // -------------------------------------------------------------------------
    RL_FENCE();
    sShm->magic = RL_STATE_MAGIC;

    gRLActive = 1;
    atexit(rl_state_shutdown);

    // (4) El juego acaba en un while(1) y siempre muere por señal (SIGTERM del
    // launcher, SIGINT de Ctrl+C), y las señales no ejecutan los atexit. Sin este
    // handler la shm y los semáforos quedan huérfanos en el kernel en cada run.
    // Se instala solo en caso de éxito para no alterar el juego en modo normal.
    {
        struct sigaction sa;
        memset(&sa, 0, sizeof(sa));
        sa.sa_handler = rl_signal_handler;
        sigemptyset(&sa.sa_mask);
        sa.sa_flags = 0;
        sigaction(SIGTERM, &sa, NULL);
        sigaction(SIGINT,  &sa, NULL);
    }

    fprintf(stderr, "[rl_state] shm %s lista (%zu bytes, sync=%d)\n",
            sShmPath, sizeof(struct RLStateShm), sSyncMode);

    if (gRLHoldUntilDecidable) {
        if (sSyncMode) {
            if (gRLAirHold != 0u) {
                fprintf(stderr, "[rl_state] frame skip activo: hold hasta decidible, max-hold=%u frames, "
                                "air-hold=%u frames\n", gRLMaxHold, gRLAirHold);
            } else {
                fprintf(stderr, "[rl_state] frame skip activo: hold hasta decidible, max-hold=%u frames, "
                                "air-hold desactivado (se aguanta hasta aterrizar)\n", gRLMaxHold);
            }
        } else {
            // Sin semaforos Python lee por polling: aguantar frames se los
            // esconderia en silencio. Se ignora el hold en vez de degradar los datos.
            fprintf(stderr, "[rl_state] --hold-until-decidable IGNORADO: requiere --state-sync "
                            "(sin semaforos el lector hace polling y no se le pueden esconder frames)\n");
        }
    }

    return 0;
}

// Acumulador del minimo de health del hold.
//
// REGLA DE LA CARGA: no acumula mientras inLevel == 0 y se RESIEMBRA al cruzar
// inLevel de 0 a 1. Sin esto, el health = 0 de los ~169 frames de carga de
// Bob-omb Battlefield dejaria healthMin = 0 en el primer hold del episodio y
// cualquier recompensa basada en daño veria una muerte que no ocurrio.
static void rl_health_min_update(void) {
    struct MarioState *m = gMarioState;

    if (!rl_in_level(m)) {
        sHealthMinValid = 0;   // invalida: el siguiente frame dentro del nivel resiembra
        return;
    }

    const int32_t h = (int32_t)m->health;
    if (!sHealthMinValid) {
        sHealthMin      = h;
        sHealthMinValid = 1;
    } else if (h < sHealthMin) {
        sHealthMin = h;
    }
}

// Publica el estado con una razon concreta. La parte de semaforos es identica
// pase lo que pase: esta funcion SIEMPRE hace sem_post(state) + sem_wait(action)
// en modo sync; la decision de publicar o aguantar la toma rl_state_tick().
static void rl_publish(uint32_t reason) {
    struct MarioState *m = gMarioState;

    sShm->frame = (uint32_t)gGlobalTimer;

    if (m != NULL) {
        sShm->pos[0] = (float)m->pos[0];
        sShm->pos[1] = (float)m->pos[1];
        sShm->pos[2] = (float)m->pos[2];

        sShm->vel[0] = (float)m->vel[0];
        sShm->vel[1] = (float)m->vel[1];
        sShm->vel[2] = (float)m->vel[2];

        sShm->forwardVel = (float)m->forwardVel;

        sShm->faceAngle[0] = (int32_t)m->faceAngle[0];
        sShm->faceAngle[1] = (int32_t)m->faceAngle[1];
        sShm->faceAngle[2] = (int32_t)m->faceAngle[2];

        sShm->action      = (uint32_t)m->action;
        sShm->prevAction  = (uint32_t)m->prevAction;
        sShm->actionState = (uint32_t)m->actionState;
        sShm->actionTimer = (uint32_t)m->actionTimer;

        sShm->numCoins = (int32_t)m->numCoins;
        sShm->health   = (int32_t)m->health;

        sShm->floorAngle  = (int32_t)m->floorAngle;

        sShm->flags = (uint32_t)m->flags;
        sShm->input = (uint32_t)m->input;

        // inLevel se calcula PRIMERO: las demas banderas derivadas dependen de el.
        const int inLevel = rl_in_level(m);
        sShm->inLevel = (uint8_t)inLevel;

        // Fuera del nivel Mario no existe (health=0, action=0): un Mario que todavia
        // no ha nacido no esta muerto, ni en el aire, ni cogiendo una estrella. Sin
        // esta guarda, isDead valia 1 durante los ~169 frames de carga y cualquier
        // entorno que empezase el episodio ahi lo terminaba en el primer step.
        sShm->isDead = (uint8_t)(inLevel && rl_is_dead(m));

        sShm->starCollected = (uint8_t)(inLevel && rl_is_star(m));

        sShm->inAir = (uint8_t)(inLevel && (m->action & ACT_FLAG_AIR) != 0);

        // Metadatos del hold. framesHeld >= 1 es un invariante del ABI: lo
        // garantiza rl_state_tick(), que incrementa el contador ANTES de decidir.
        // Con el frame skip apagado se publica cada frame => vale 1 siempre.
        // healthMin usa el acumulador si esta sembrado; si no (primer frame tras
        // la carga), el health actual, que es lo mismo para un hold de 1 frame.
        sShm->framesHeld    = (sFramesHeld > 0) ? sFramesHeld : 1u;
        sShm->publishReason = reason;
        sShm->healthMin     = sHealthMinValid ? sHealthMin : (int32_t)m->health;

        // Mismo contrato que las demas banderas derivadas: fuera del nivel los
        // objetos no existen (o son los del area anterior a medio descargar), asi
        // que el bloque de enemigos se publica vacio en vez de con basura.
        if (inLevel) {
            rl_collect_enemies(m);
        } else {
            sShm->numEnemies = 0;
            memset(sShm->enemies, 0, sizeof(sShm->enemies));
        }
    } else {
        sShm->inLevel = 0;
        sShm->numEnemies = 0;
        memset(sShm->enemies, 0, sizeof(sShm->enemies));

        // Coherente con el resto de campos de esta rama: sin Mario, health vale 0
        // y healthMin tambien. framesHeld respeta el invariante >= 1.
        sShm->framesHeld    = (sFramesHeld > 0) ? sFramesHeld : 1u;
        sShm->publishReason = reason;
        sShm->healthMin     = 0;
    }

    // Hold consumido: el siguiente empieza de cero y el acumulador de health se
    // resiembra en el proximo tick con el health de ese frame.
    sFramesHeld     = 0;
    sHealthMinValid = 0;

    // Asegura que todas las escrituras del estado sean visibles antes del post.
    RL_FENCE();

    if (!sSyncMode) {
        return;
    }

    // Estado publicado: despertar a Python.
    if (sStateSem != SEM_FAILED) {
        sem_post(sStateSem);
    }

    // Esperar la acción del agente (reintentar si nos interrumpe una señal).
    if (sActionSem != SEM_FAILED) {
        while (sem_wait(sActionSem) != 0) {
            if (errno != EINTR) {
                fprintf(stderr, "[rl_state] sem_wait fallo: %s\n", strerror(errno));
                break;
            }
        }

        RL_FENCE();
        gRLActionBits = sShm->actionBits;
        gRLButtons    = RL_ACTION_BUTTONS(gRLActionBits);
        gRLStickX     = RL_ACTION_STICK_X(gRLActionBits);
        gRLStickY     = RL_ACTION_STICK_Y(gRLActionBits);
    }
}

void rl_state_publish(void) {
    if (sShm == NULL) {
        return;
    }
    if (sFramesHeld == 0) {
        rl_health_min_update();
        sFramesHeld = 1;
    }
    rl_publish(RL_PUB_DISABLED);
}

// PRECONDICION: sFramesHeld ya cuenta el frame en curso (se llama DESPUES del
// incremento de rl_state_tick()). Llamarla antes del incremento daria un tope
// efectivo de gRLMaxHold + 1 frames. Hoy el unico llamador es rl_state_tick().
uint32_t rl_hold_reason(void) {
    // Feature apagada, o encendida sin semaforos: se publica cada frame. El
    // segundo caso importa — sin --state-sync un lector hace polling y
    // aguantar frames se los esconderia sin que se enterase (el aviso lo da
    // rl_state_init()).
    if (!gRLHoldUntilDecidable || !sSyncMode) {
        return RL_PUB_DISABLED;
    }

    struct MarioState *m = gMarioState;

    // NOT_IN_LEVEL se evalua PRIMERO y corta: fuera del nivel Mario no existe
    // (health = 0, action = 0) y los otros predicados no significan nada. Si se
    // evaluase despues, health < 0x100 marcaria DEAD durante toda la carga.
    if (!rl_in_level(m)) {
        return RL_PUB_NOT_IN_LEVEL;
    }

    uint32_t reason = 0;

    if (rl_is_dead(m)) {
        reason |= RL_PUB_DEAD;
    }
    if (rl_is_star(m)) {
        reason |= RL_PUB_STAR;
    }

    // Decidible: Mario esta en el suelo y en control, es decir en los grupos de
    // acciones STATIONARY o MOVING, sin ACT_FLAG_AIR y sin ACT_FLAG_ATTACKING.
    //   - ACT_GROUP_AIRBORNE / CUTSCENE / AUTOMATIC / OBJECT: el input apenas
    //     cambia el resultado, mantener la accion es gratis.
    //   - ACT_GROUP_SUBMERGED queda FUERA por decision explicita: en Bob-omb
    //     Battlefield (el unico nivel del TFG) no hay agua. Si Mario acabase
    //     sumergido, el hold sale por maxHold como cualquier otro estado.
    //   - ACT_FLAG_AIR filtra las acciones de grupo STATIONARY/MOVING que se
    //     ejecutan en el aire (p.ej. ACT_AIR_THROW_LAND).
    //   - ACT_FLAG_ATTACKING filtra los deslizamientos y patadas en curso, que
    //     no son interrumpibles y donde decidir tampoco sirve de nada.
    const uint32_t group = (uint32_t)(m->action & ACT_GROUP_MASK);
    const int decidable = (group == (uint32_t)ACT_GROUP_STATIONARY ||
                           group == (uint32_t)ACT_GROUP_MOVING)
                          && (m->action & ACT_FLAG_AIR) == 0
                          && (m->action & ACT_FLAG_ATTACKING) == 0;
    if (decidable) {
        reason |= RL_PUB_DECIDABLE;
    }

    // PRECONDICION: sFramesHeld YA incluye el frame en curso, porque
    // rl_state_tick() lo incrementa ANTES de llamar aqui. Por eso la comparacion
    // NO lleva "+ 1": con gRLMaxHold == N se aguantan exactamente N frames y se
    // publica con framesHeld == N. Con gRLMaxHold == 1 el primer frame del hold
    // ya cumple 1 >= 1, asi que se publica en todos los frames (equivalente al
    // comportamiento sin frame skip).
    if (sFramesHeld >= gRLMaxHold) {
        reason |= RL_PUB_MAXHOLD;
    }

    // Hueco de decision en el aire. Sin esto el agente NUNCA recibe el testigo
    // mientras Mario vuela (el filtro de decidible excluye ACT_FLAG_AIR), asi
    // que no puede ejecutar dive (B), ground pound (Z) ni patada aerea (A):
    // esas acciones se piden DURANTE ACT_JUMP. Con gRLAirHold = N se publica
    // cada N frames de vuelo.
    //   - Se usa ACT_FLAG_AIR y NO el grupo ACT_GROUP_AIRBORNE a proposito: es
    //     exactamente el complemento del filtro de decidibilidad, asi que cubre
    //     tambien las acciones de grupo STATIONARY/MOVING que ocurren en el
    //     aire (p.ej. ACT_AIR_THROW_LAND).
    //   - La comparacion va SIN "+ 1", igual que la de MAXHOLD: sFramesHeld ya
    //     incluye el frame en curso (precondicion de esta funcion).
    //   - gRLAirHold == 0 desactiva el hueco.
    //   - Si gRLAirHold > gRLMaxHold gana el mas restrictivo (MAXHOLD): ambos
    //     terminos se OR-ean, el primero que se cumple publica.
    if (gRLAirHold != 0u && (m->action & ACT_FLAG_AIR) != 0
        && sFramesHeld >= gRLAirHold) {
        reason |= RL_PUB_AIR_GAP;
    }

    return reason;
}

void rl_state_tick(void) {
    if (sShm == NULL) {
        return;
    }

    // El minimo de health se acumula en TODOS los frames del hold, tambien en
    // los que no se publican: si no, un golpe recibido a mitad de hold y curado
    // antes del final seria invisible para el agente.
    rl_health_min_update();

    // Se incrementa ANTES de decidir, de modo que al publicar valga >= 1.
    // Es la PRECONDICION de rl_hold_reason(): su comparacion de MAXHOLD es
    // `sFramesHeld >= gRLMaxHold` sin "+ 1" justamente porque este incremento ya
    // ha contado el frame en curso. Con gRLMaxHold == N se aguantan exactamente
    // N frames por accion y se publica con framesHeld == N.
    if (sFramesHeld < 0xFFFFFFFFu) {
        sFramesHeld++;
    }

    const uint32_t reason = rl_hold_reason();

    // RUTA DE HOLD: return inmediato. Ni un sem_post ni un sem_wait, para que el
    // handshake con Python siga siendo estrictamente alterno (un post por cada
    // accion recibida). El controlador sigue leyendo gRLButtons/gRLStick*, que no
    // se han tocado: la ultima accion recibida se repite este frame.
    if (reason == 0) {
        return;
    }

    rl_publish(reason);
}

void rl_state_shutdown(void) {
    if (sShutdownDone) {
        return;
    }
    sShutdownDone = 1;

    gRLActive     = 0;
    gRLSyncActive = 0;

    if (sShm != NULL) {
        // (3) El mapeo de Python sobrevive al shm_unlink, así que marcamos la shm
        // como muerta para que detecte el cierre en vez de leer datos rancios.
        sShm->magic = 0;
        RL_FENCE();
        munmap(sShm, sizeof(struct RLStateShm));
        sShm = NULL;
    }
    if (sShmFd >= 0) {
        close(sShmFd);
        sShmFd = -1;
    }
    if (sShmPath[0] != '\0') {
        shm_unlink(sShmPath);
    }

    if (sSyncMode) {
        if (sStateSem != SEM_FAILED) {
            // Un post final evita que Python quede bloqueado si el juego muere.
            sem_post(sStateSem);
            sem_close(sStateSem);
            sStateSem = SEM_FAILED;
        }
        if (sActionSem != SEM_FAILED) {
            sem_close(sActionSem);
            sActionSem = SEM_FAILED;
        }
        if (sStateSemPath[0] != '\0') {
            sem_unlink(sStateSemPath);
        }
        if (sActionSemPath[0] != '\0') {
            sem_unlink(sActionSemPath);
        }
        sSyncMode = 0;
    }
}
