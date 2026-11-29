#ifndef ENEMY_OVERRIDE_H
#define ENEMY_OVERRIDE_H

#include "types.h"

/*
 * Override de la posicion de spawn de los enemigos (flag CLI --enemy).
 *
 * Formato:  --enemy TYPE,IDX,X,Y,Z     (repetible, hasta ENEMY_OVERRIDE_MAX veces)
 *
 *   TYPE  uno de: goomba | spawner | bobomb | bobomb_still | koopa
 *   IDX   indice del enemigo DENTRO DE SU TIPO, en orden de aparicion en la
 *         lista de macro objects del area (0 = el primero). La numeracion es
 *         por tipo e independiente del orden por distancia que usa rl_state.
 *   X,Z   coordenadas absolutas, clampadas a s16 en el parse.
 *   Y     coordenada absoluta, o el literal "auto" para pegar el enemigo al
 *         suelo con find_floor(x, 20000, z) + 1.
 *
 * Quien lo consume:
 *   - goomba / spawner / bobomb / bobomb_still -> spawn_macro_objects()
 *     en src/game/macro_special_objects.c (parchea el macroObject[] local
 *     antes de spawn_object_abs_with_rot).
 *   - koopa -> spawn_objects_from_info() en src/game/object_list_processor.c
 *     (parchea spawnInfo->startPos antes de que se copie a oPos; oHome se
 *     deriva de oPos en bhv_cmd_set_home, asi que sigue al override).
 *
 * Fallback: si Y es "auto" y find_floor no encuentra suelo, el enemigo NO se
 * mueve (se queda en su posicion original) y se avisa por stderr.
 *
 * Nota: esto NO forma parte del ABI de rl_state; es solo input por CLI, igual
 * que --spawn-x/-y/-z (ver src/pc/spawn_override.h).
 */

#define ENEMY_OVERRIDE_MAX 32

enum EnemyKind {
    EK_GOOMBA,       // macro_goomba                  (bhvGoomba)
    EK_SPAWNER,      // macro_goomba_triplet_spawner  (bhvGoombaTripletSpawner)
    EK_BOBOMB,       // macro_bobomb                  (bhvBobomb)
    EK_BOBOMB_STILL, // macro_bobomb_still            (bhvBobomb, bp2 = 1)
    EK_KOOPA,        // spawn info con bhvKoopa (Koopa the Quick / koopa normal)
    EK_COUNT
};

struct EnemyOverride {
    s8 kind;  // enum EnemyKind
    s8 hasY;  // 0 = auto-floor con find_floor(), 1 = Y explicita
    s16 idx;  // indice dentro del tipo
    f32 x;
    f32 y;    // valido solo si hasY == 1
    f32 z;
};

extern struct EnemyOverride gEnemyOverrides[ENEMY_OVERRIDE_MAX];
extern s32 gEnemyOverrideCount;

// Devuelve el override de (kind, idx) o NULL si no hay ninguno.
const struct EnemyOverride *enemy_override_find(s8 kind, s16 idx);

// presetID de spawn_macro_objects() -> enum EnemyKind, o -1 si no es un
// enemigo trackeable (incluido macro_koopa, que se cuenta por spawn info).
s8 enemy_override_kind_from_preset(s32 presetID);

// Nombre CLI -> enum EnemyKind, o -1 si el nombre no existe.
s8 enemy_override_kind_from_name(const char *name);

// enum EnemyKind -> nombre CLI (para los logs). "?" si esta fuera de rango.
const char *enemy_override_kind_name(s8 kind);

#endif // ENEMY_OVERRIDE_H
