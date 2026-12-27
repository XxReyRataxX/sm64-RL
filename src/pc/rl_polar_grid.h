#ifndef RL_POLAR_GRID_H
#define RL_POLAR_GRID_H

// -----------------------------------------------------------------------------
// rl_polar_grid — Rejilla polar de enemigos centrada en Mario y rotada por su
// yaw (faceAngle[1]), para el estado RL compartido (Gymnasium).
//
// Sustituye al array RLEnemy[16]: en vez de exponer enemigos individuales con
// posicion absoluta, se proyecta cada enemigo a una celda (sector, anillo, tipo)
// y se cuenta por celda. Tamaño fijo, invariante al numero de enemigos del
// nivel, e informacion espacial ya "masticada" para la red.
//
// Convencion: el sector 0 es SIEMPRE "delante de Mario" (angulo relativo a
// faceAngle[1] == 0) y los sectores crecen en sentido horario visto desde
// arriba. Los anillos dividen la distancia euclidea XZ a Mario.
// -----------------------------------------------------------------------------

#include <stdint.h>

// struct MarioState la define src/types.h; forward-decl para no arrastrar el
// header completo a los consumidores que solo necesitan el prototipo.
struct MarioState;

// --- Dimensionado (constantes fijas) -----------------------------------------
// Si se cambian, hay que rehacer SHM_FMT / observation_space del lado Python y
// bumpear RL_STATE_VERSION (ver rl_state.h).
#define RL_POLAR_SECTORS 8   // 45 grados por sector
#define RL_POLAR_RINGS   3   // [0,500) / [500,1000) / [1000,2000)
#define RL_POLAR_TYPES   4   // Goomba / Bob-omb / Chain Chomp / King Bob-omb

// Radio maximo: fuera de el, el enemigo no se contabiliza.
#define RL_POLAR_RADIUS_MAX  2000.0f
// Cortes de anillo (unidades SM64).
#define RL_POLAR_RING_INNER  500.0f
#define RL_POLAR_RING_MID    1000.0f

// --- Tipos de enemigo (indice en la dimension TYPES de la rejilla) -----------
typedef enum RLEnemyType {
    RL_ENEMY_GOOMBA      = 0,
    RL_ENEMY_BOBOMB      = 1,
    RL_ENEMY_CHAIN_CHOMP = 2,
    RL_ENEMY_KING_BOBOMB = 3,
} RLEnemyType;

// Construye la rejilla polar del frame actual.
//
//   out_grid           : rejilla [sector][anillo][tipo] con el conteo por celda.
//                        Se inicializa a ceros dentro de la funcion.
//   out_dist_nearest   : distancia XZ al enemigo mas cercano dentro del radio;
//                        RL_POLAR_RADIUS_MAX si no hay ninguno.
//   out_num_in_radius  : numero total de enemigos de la lista blanca dentro del
//                        radio maximo.
//
// Recorre las object lists de enemigos de BoB, filtra por la lista blanca de
// behaviors (y una lista negra explicita del Bob-omb rosa), salta inactivos y
// los que caen fuera del radio. No usa oDistanceToMario / oAngleToMario (son
// scratch con centinelas): recalcula distancia y angulo desde las posiciones.
void rl_polar_grid_build(const struct MarioState *m,
                         uint32_t out_grid[RL_POLAR_SECTORS][RL_POLAR_RINGS][RL_POLAR_TYPES],
                         float *out_dist_nearest,
                         uint32_t *out_num_in_radius);

#endif // RL_POLAR_GRID_H
