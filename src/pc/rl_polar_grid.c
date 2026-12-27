// -----------------------------------------------------------------------------
// rl_polar_grid.c — Construccion de la rejilla polar de enemigos.
//
// Una sola pasada por las object lists donde viven los enemigos de Bob-omb
// Battlefield (PUSHABLE, GENACTOR, DESTRUCTIVE). Para cada objeto activo de la
// lista blanca de behaviors, se calcula la distancia XZ y el angulo relativo a
// la cara de Mario, se proyecta a una celda (sector, anillo, tipo) y se
// incrementa el conteo. En la misma pasada se actualizan los escalares
// auxiliares distToNearestEnemy y numEnemiesInRadius.
// -----------------------------------------------------------------------------

#include <stdint.h>
#include <string.h>
#include <math.h>

#include "sm64.h"
#include "types.h"
#include "object_fields.h"
#include "object_constants.h"
#include "behavior_data.h"

#include "game/object_list_processor.h"
#include "game/object_helpers.h"
#include "engine/math_util.h"

#include "rl_polar_grid.h"

// Object lists donde viven los enemigos de interes (mismas tres que usaba
// rl_collect_enemies): PUSHABLE (koopas y bob-ombs empujables), GENACTOR
// (goombas, chain chomp, King Bob-omb) y DESTRUCTIVE (bob-ombs que explotan).
static const s32 sRLEnemyLists[] = {
    OBJ_LIST_PUSHABLE,
    OBJ_LIST_GENACTOR,
    OBJ_LIST_DESTRUCTIVE,
};

// Clasifica un objeto en un RLEnemyType. Devuelve -1 si el objeto no pertenece
// a la lista blanca (el caso de la gran mayoria de objetos de las listas).
//
// Lista blanca:  bhvGoomba -> GOOMBA, bhvBobomb -> BOBOMB,
//                bhvChainChomp -> CHAIN_CHOMP, bhvKingBobomb -> KING_BOBOMB.
//
// Lista negra explicita (Bob-omb rosa, NPC amistoso que no hace daño): se
// descarta ANTES de comparar con bhvBobomb. La lista blanca ya los excluiria por
// omision, pero se dejan explicitos por legibilidad (ignorarlos es intencional,
// no un olvido) y por seguridad (si alguien amplia la lista blanca con un
// behavior que capturase al rosa, esta guarda lo sigue filtrando).
static int rl_enemy_type_of(struct Object *obj) {
    // Bob-omb rosa, NPC amistoso: fuera explicitamente.
    if (obj_has_behavior(obj, bhvBobombBuddy) ||
        obj_has_behavior(obj, bhvBobombBuddyOpensCannon)) {
        return -1;
    }

    if (obj_has_behavior(obj, bhvGoomba)) {
        return RL_ENEMY_GOOMBA;
    }
    if (obj_has_behavior(obj, bhvBobomb)) {
        return RL_ENEMY_BOBOMB;
    }
    if (obj_has_behavior(obj, bhvChainChomp)) {
        return RL_ENEMY_CHAIN_CHOMP;
    }
    if (obj_has_behavior(obj, bhvKingBobomb)) {
        return RL_ENEMY_KING_BOBOMB;
    }
    return -1;
}

void rl_polar_grid_build(const struct MarioState *m,
                         uint32_t out_grid[RL_POLAR_SECTORS][RL_POLAR_RINGS][RL_POLAR_TYPES],
                         float *out_dist_nearest,
                         uint32_t *out_num_in_radius) {
    memset(out_grid, 0, sizeof(uint32_t) * RL_POLAR_SECTORS * RL_POLAR_RINGS * RL_POLAR_TYPES);
    *out_dist_nearest  = RL_POLAR_RADIUS_MAX;
    *out_num_in_radius = 0;

    if (m == NULL || gObjectLists == NULL) {
        return;
    }

    for (size_t li = 0; li < sizeof(sRLEnemyLists) / sizeof(sRLEnemyLists[0]); li++) {
        struct ObjectNode *listHead = &gObjectLists[sRLEnemyLists[li]];
        struct ObjectNode *node     = listHead->next;

        while (node != NULL && node != listHead) {
            struct Object *obj = (struct Object *) node;
            node = node->next;   // avanzar ANTES de tocar obj

            // ACTIVE_FLAG_DEACTIVATED == 0: objeto en la lista pero ya muerto,
            // pendiente de que unload_deactivated_objects_in_list() lo saque.
            if (obj->activeFlags == ACTIVE_FLAG_DEACTIVATED) {
                continue;
            }

            int type = rl_enemy_type_of(obj);
            if (type < 0) {
                continue;
            }

            // Distancia XZ (no Y): la rejilla es una proyeccion sobre el plano.
            f32 dx = (f32) obj->oPosX - (f32) m->pos[0];
            f32 dz = (f32) obj->oPosZ - (f32) m->pos[2];
            f32 dist = sqrtf(dx * dx + dz * dz);

            if (dist >= RL_POLAR_RADIUS_MAX) {
                continue;
            }

            // Sector relativo a la cara de Mario. atan2s devuelve el angulo
            // binario N64 (s16); la resta con faceAngle[1] y el cast a u16 hacen
            // el wrap correcto. sector 0 = delante de Mario.
            s16 angleWorld = atan2s(dz, dx);
            s16 angleRel   = angleWorld - m->faceAngle[1];
            u16 angleU     = (u16) angleRel;
            u32 sector     = ((u32) angleU * RL_POLAR_SECTORS) / 65536u;

            // Anillo por los cortes fijos (3 comparaciones).
            u32 ring = (dist < RL_POLAR_RING_INNER) ? 0u
                     : (dist < RL_POLAR_RING_MID)   ? 1u
                     :                                2u;

            out_grid[sector][ring][type]++;

            if (dist < *out_dist_nearest) {
                *out_dist_nearest = dist;
            }
            (*out_num_in_radius)++;
        }
    }
}
