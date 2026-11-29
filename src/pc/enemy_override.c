#include <stddef.h>
#include <string.h>

#include "sm64.h"
#include "macro_preset_names.h"

#include "enemy_override.h"

/*
 * Tabla de overrides de posicion de enemigos. Se rellena una sola vez en
 * main() (src/pc/pc_main.c) al parsear los flags --enemy y despues es
 * read-only, asi que no necesita sincronizacion con el game loop.
 */
struct EnemyOverride gEnemyOverrides[ENEMY_OVERRIDE_MAX];
s32 gEnemyOverrideCount = 0;

// Mismo orden que enum EnemyKind: es la fuente de verdad de los nombres CLI.
static const char *sEnemyKindNames[EK_COUNT] = {
    "goomba",
    "spawner",
    "bobomb",
    "bobomb_still",
    "koopa",
};

const char *enemy_override_kind_name(s8 kind) {
    if (kind < 0 || kind >= EK_COUNT) {
        return "?";
    }
    return sEnemyKindNames[kind];
}

s8 enemy_override_kind_from_name(const char *name) {
    s32 i;

    if (name == NULL) {
        return -1;
    }
    for (i = 0; i < EK_COUNT; i++) {
        if (strcmp(name, sEnemyKindNames[i]) == 0) {
            return (s8) i;
        }
    }
    return -1;
}

const struct EnemyOverride *enemy_override_find(s8 kind, s16 idx) {
    s32 i;

    if (kind < 0) {
        return NULL;
    }
    for (i = 0; i < gEnemyOverrideCount; i++) {
        if (gEnemyOverrides[i].kind == kind && gEnemyOverrides[i].idx == idx) {
            return &gEnemyOverrides[i];
        }
    }
    return NULL;
}

s8 enemy_override_kind_from_preset(s32 presetID) {
    switch (presetID) {
        case macro_goomba:
            return EK_GOOMBA;
        case macro_goomba_triplet_spawner:
            return EK_SPAWNER;
        case macro_bobomb:
            return EK_BOBOMB;
        case macro_bobomb_still:
            return EK_BOBOMB_STILL;
        default:
            // macro_koopa / macro_koopa_shellless incluidos: el koopa de BoB no
            // es un macro object, viene de un OBJECT_WITH_ACTS del level script
            // y se cuenta en spawn_objects_from_info().
            return -1;
    }
}
