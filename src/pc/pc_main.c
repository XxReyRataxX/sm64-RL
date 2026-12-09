#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <math.h>

#ifdef TARGET_WEB
#include <emscripten.h>
#include <emscripten/html5.h>
#endif

#include "sm64.h"

#include "game/memory.h"
#include "audio/external.h"

#include "gfx/gfx_pc.h"
#include "gfx/gfx_opengl.h"
#include "gfx/gfx_direct3d11.h"
#include "gfx/gfx_direct3d12.h"
#include "gfx/gfx_dxgi.h"
#include "gfx/gfx_glx.h"
#include "gfx/gfx_sdl.h"
#include "gfx/gfx_dummy.h"

#include "audio/audio_api.h"
#include "audio/audio_wasapi.h"
#include "audio/audio_pulse.h"
#include "audio/audio_alsa.h"
#include "audio/audio_sdl.h"
#include "audio/audio_null.h"

#include "controller/controller_keyboard.h"

#include "configfile.h"

#include "rl_state.h"

#include "spawn_override.h"

#include "enemy_override.h"

#include "compat.h"

#define CONFIG_FILE "sm64config.txt"

OSMesg gMainReceivedMesg;
OSMesgQueue gSIEventMesgQueue;

s8 gResetTimer;
s8 gNmiResetBarsTimer;
s8 gDebugLevelSelect;
s8 gShowProfiler;
s8 gShowDebugText;
s8 gAutoStartLevelNum;
s8 gAutoStartActNum = 1;
float gSpeedMultiplier = 1.0f;
// Headless mode: when 1 the dummy graphics backend is used (no window, no GPU)
s8 gNoRender = 0;

// Silenciado de musica para RL (--no-music): la consume
// seq_player_play_sequence() en src/audio/external.c; ver src/pc/no_music.h.
// Los SFX NO se tocan.
s8 gNoMusic = 0;

// Override del spawn de Mario (--spawn-x / --spawn-y / --spawn-z / --spawn-yaw).
// Lo consume init_mario() en src/game/mario.c; ver src/pc/spawn_override.h.
s8 gSpawnOverride = 0;
s8 gSpawnHasY = 0;
f32 gSpawnX = 0.0f;
f32 gSpawnY = 0.0f;
f32 gSpawnZ = 0.0f;
s16 gSpawnYaw = 0;

// Flags de presencia internos: el override necesita al menos X y Z
static s8 sSpawnHasX = 0;
static s8 sSpawnHasZ = 0;

// startPos de gMarioSpawnInfo es Vec3s, asi que las coordenadas se clampan a s16
static f32 spawn_clamp_coord(const char *name, f32 v) {
    if (v > 32767.0f) {
        fprintf(stderr, "[spawn] %s = %f fuera de rango s16, clampado a 32767\n", name, (double) v);
        return 32767.0f;
    }
    if (v < -32767.0f) {
        fprintf(stderr, "[spawn] %s = %f fuera de rango s16, clampado a -32767\n", name, (double) v);
        return -32767.0f;
    }
    return v;
}

// Las coordenadas de macro objects y de SpawnInfo::startPos son s16
static f32 enemy_clamp_coord(const char *axis, f32 v) {
    if (v > 32767.0f) {
        fprintf(stderr, "[enemy] %s = %f fuera de rango s16, clampado a 32767\n", axis, (double) v);
        return 32767.0f;
    }
    if (v < -32767.0f) {
        fprintf(stderr, "[enemy] %s = %f fuera de rango s16, clampado a -32767\n", axis, (double) v);
        return -32767.0f;
    }
    return v;
}

// Parsea un "TYPE,IDX,X,Z" de --enemy y lo anade a gEnemyOverrides. La Y se
// resuelve siempre con find_floor() en el consumer (hasY=0), para que el
// enemigo caiga al suelo sin que el usuario tenga que medirlo.
// Cualquier error solo avisa por stderr; el arranque continua sin ese override.
static void enemy_override_parse(const char *spec) {
    char buf[128];
    char *fields[4];
    char *tok;
    s32 n = 0;
    s8 kind;
    s16 idx;
    struct EnemyOverride *ov;

    if (gEnemyOverrideCount >= ENEMY_OVERRIDE_MAX) {
        fprintf(stderr, "[enemy] limite de %d overrides alcanzado, se ignora '%s'\n",
                ENEMY_OVERRIDE_MAX, spec);
        return;
    }

    strncpy(buf, spec, sizeof(buf) - 1);
    buf[sizeof(buf) - 1] = '\0';

    for (tok = strtok(buf, ","); tok != NULL && n < 4; tok = strtok(NULL, ",")) {
        fields[n++] = tok;
    }
    if (n != 4) {
        fprintf(stderr, "[enemy] '%s' no tiene el formato TYPE,IDX,X,Z: se ignora\n", spec);
        return;
    }

    kind = enemy_override_kind_from_name(fields[0]);
    if (kind < 0) {
        fprintf(stderr,
                "[enemy] tipo desconocido '%s' (validos: goomba, spawner, bobomb, "
                "bobomb_still, koopa): se ignora\n",
                fields[0]);
        return;
    }

    idx = (s16) atoi(fields[1]);
    if (idx < 0) {
        fprintf(stderr, "[enemy] indice negativo en '%s': se ignora\n", spec);
        return;
    }
    if (enemy_override_find(kind, idx) != NULL) {
        fprintf(stderr, "[enemy] %s/%d ya tenia override, el anterior gana: se ignora '%s'\n",
                enemy_override_kind_name(kind), (int) idx, spec);
        return;
    }

    ov = &gEnemyOverrides[gEnemyOverrideCount];
    ov->kind = kind;
    ov->idx = idx;
    ov->x = enemy_clamp_coord("X", (f32) atof(fields[2]));
    ov->z = enemy_clamp_coord("Z", (f32) atof(fields[3]));
    ov->hasY = 0;
    ov->y = 0.0f;

    gEnemyOverrideCount++;
    fprintf(stderr, "[enemy] override %s/%d -> (%.0f, auto-floor, %.0f)\n",
            enemy_override_kind_name(kind), (int) idx, (double) ov->x, (double) ov->z);
}

// RL state export (--state-shm <name> / --state-sync)
static const char *sRLShmName = NULL;
static int sRLSyncMode = 0;
static s8 sRLMaxHoldGiven = 0;   // solo para avisar si se dio --max-hold sin el hold
static s8 sRLAirHoldGiven = 0;   // idem para --air-hold

static struct AudioAPI *audio_api;
static struct GfxWindowManagerAPI *wm_api;
static struct GfxRenderingAPI *rendering_api;

extern void gfx_run(Gfx *commands);
extern void thread5_game_loop(void *arg);
extern void create_next_audio_buffer(s16 *samples, u32 num_samples);
void game_loop_one_iteration(void);

void dispatch_audio_sptask(UNUSED struct SPTask *spTask) {
}

void set_vblank_handler(UNUSED s32 index, UNUSED struct VblankHandler *handler, UNUSED OSMesgQueue *queue, UNUSED OSMesg *msg) {
}

static uint8_t inited = 0;

#include "game/game_init.h" // for gGlobalTimer
void exec_display_list(struct SPTask *spTask) {
    if (!inited) {
        return;
    }
    gfx_run((Gfx *)spTask->task.t.data_ptr);
}

#define printf

#ifdef VERSION_EU
#define SAMPLES_HIGH 656
#define SAMPLES_LOW 640
#else
#define SAMPLES_HIGH 544
#define SAMPLES_LOW 528
#endif

void produce_one_frame(void) {
    gfx_start_frame();
    game_loop_one_iteration();
    
    int samples_left = audio_api->buffered();
    u32 num_audio_samples = samples_left < audio_api->get_desired_buffered() ? SAMPLES_HIGH : SAMPLES_LOW;
    //printf("Audio samples: %d %u\n", samples_left, num_audio_samples);
    s16 audio_buffer[SAMPLES_HIGH * 2 * 2];
    for (int i = 0; i < 2; i++) {
        /*if (audio_cnt-- == 0) {
            audio_cnt = 2;
        }
        u32 num_audio_samples = audio_cnt < 2 ? 528 : 544;*/
        create_next_audio_buffer(audio_buffer + i * (num_audio_samples * 2), num_audio_samples);
    }
    //printf("Audio samples before submitting: %d\n", audio_api->buffered());
    audio_api->play((u8 *)audio_buffer, 2 * num_audio_samples * 4);

    gfx_end_frame();

    // RL hook: tick del subsistema RL. Publica el estado en memoria compartida
    // (en modo --state-sync la llamada bloquea hasta que el agente envia una
    // accion) o AGUANTA la accion anterior sin publicar, si el frame skip de
    // --hold-until-decidable esta activo y este frame no es un punto de decision.
    if (sRLShmName != NULL) {
        rl_state_tick();
    }
}

#ifdef TARGET_WEB
static void em_main_loop(void) {
}

static void request_anim_frame(void (*func)(double time)) {
    EM_ASM(requestAnimationFrame(function(time) {
        dynCall("vd", $0, [time]);
    }), func);
}

static void on_anim_frame(double time) {
    static double target_time;

    time *= 0.03; // milliseconds to frame count (33.333 ms -> 1)

    if (time >= target_time + 10.0) {
        // We are lagging 10 frames behind, probably due to coming back after inactivity,
        // so reset, with a small margin to avoid potential jitter later.
        target_time = time - 0.010;
    }

    for (int i = 0; i < 2; i++) {
        // If refresh rate is 15 Hz or something we might need to generate two frames
        if (time >= target_time) {
            produce_one_frame();
            target_time = target_time + 1.0;
        }
    }

    request_anim_frame(on_anim_frame);
}
#endif

static void save_config(void) {
    configfile_save(CONFIG_FILE);
}

static void on_fullscreen_changed(bool is_now_fullscreen) {
    configFullscreen = is_now_fullscreen;
}

void main_func(void) {
#ifdef USE_SYSTEM_MALLOC
    main_pool_init();
    gGfxAllocOnlyPool = alloc_only_pool_init();
#else
    static u64 pool[0x165000/8 / 4 * sizeof(void *)];
    main_pool_init(pool, pool + sizeof(pool) / sizeof(pool[0]));
#endif
    gEffectsMemoryPool = mem_pool_init(0x4000, MEMORY_POOL_LEFT);

    configfile_load(CONFIG_FILE);
    atexit(save_config);

#ifdef TARGET_WEB
    emscripten_set_main_loop(em_main_loop, 0, 0);
    request_anim_frame(on_anim_frame);
#endif

    if (gNoRender) {
        // Headless mode (--no-render): no window, no GPU context.
        rendering_api = &gfx_dummy_renderer_api;
        wm_api = &gfx_dummy_wm_api;
    } else {
#if defined(ENABLE_DX12)
    rendering_api = &gfx_direct3d12_api;
    wm_api = &gfx_dxgi_api;
#elif defined(ENABLE_DX11)
    rendering_api = &gfx_direct3d11_api;
    wm_api = &gfx_dxgi_api;
#elif defined(ENABLE_OPENGL)
    rendering_api = &gfx_opengl_api;
    #if defined(__linux__) || defined(__BSD__)
        wm_api = &gfx_glx;
    #else
        wm_api = &gfx_sdl;
    #endif
#else
    rendering_api = &gfx_dummy_renderer_api;
    wm_api = &gfx_dummy_wm_api;
#endif
    }

    gfx_init(wm_api, rendering_api, "Super Mario 64 PC-Port", !gNoRender && configFullscreen);

    wm_api->set_fullscreen_changed_callback(on_fullscreen_changed);
    wm_api->set_keyboard_callbacks(keyboard_on_key_down, keyboard_on_key_up, keyboard_on_all_keys_up);
    
#if HAVE_WASAPI
    if (audio_api == NULL && audio_wasapi.init()) {
        audio_api = &audio_wasapi;
    }
#endif
#if HAVE_PULSE_AUDIO
    if (audio_api == NULL && audio_pulse.init()) {
        audio_api = &audio_pulse;
    }
#endif
#if HAVE_ALSA
    if (audio_api == NULL && audio_alsa.init()) {
        audio_api = &audio_alsa;
    }
#endif
#ifdef TARGET_WEB
    if (audio_api == NULL && audio_sdl.init()) {
        audio_api = &audio_sdl;
    }
#endif
    if (audio_api == NULL) {
        audio_api = &audio_null;
    }

    audio_init();
    sound_init();

    // RL state export: inicializar la shm antes de entrar al game loop.
    if (sRLShmName != NULL) {
        if (rl_state_init(sRLShmName, sRLSyncMode) != 0) {
            // Si falla, seguimos sin export en lugar de abortar el episodio.
            sRLShmName = NULL;
        }
    }

    thread5_game_loop(NULL);
#ifdef TARGET_WEB
    /*for (int i = 0; i < atoi(argv[1]); i++) {
        game_loop_one_iteration();
    }*/
    inited = 1;
#else
    inited = 1;
    while (1) {
        wm_api->main_loop(produce_one_frame);
    }
#endif
}

#if defined(_WIN32) || defined(_WIN64)
#include <windows.h>
int WINAPI WinMain(UNUSED HINSTANCE hInstance, UNUSED HINSTANCE hPrevInstance, UNUSED LPSTR pCmdLine, UNUSED int nCmdShow) {
    main_func();
    return 0;
}
#else
int main(int argc, char *argv[]) {
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--level") == 0 && i + 1 < argc) {
            gAutoStartLevelNum = (s8)atoi(argv[++i]);
            gDebugLevelSelect = 1;
        } else if (strcmp(argv[i], "--star") == 0 && i + 1 < argc) {
            gAutoStartActNum = (s8)atoi(argv[++i]);
            if (gAutoStartActNum < 1) gAutoStartActNum = 1;
            if (gAutoStartActNum > 6) gAutoStartActNum = 6;
        } else if (strcmp(argv[i], "--speed") == 0 && i + 1 < argc) {
            gSpeedMultiplier = (float)atof(argv[++i]);
            if (gSpeedMultiplier < 1.0f) gSpeedMultiplier = 1.0f;
            if (gSpeedMultiplier > 100.0f) gSpeedMultiplier = 100.0f;
        } else if (strcmp(argv[i], "--no-render") == 0) {
            gNoRender = 1;
        } else if (strcmp(argv[i], "--no-music") == 0) {
            gNoMusic = 1;
        } else if (strcmp(argv[i], "--state-shm") == 0 && i + 1 < argc) {
            sRLShmName = argv[++i];
        } else if (strcmp(argv[i], "--state-sync") == 0) {
            sRLSyncMode = 1;
        } else if (strcmp(argv[i], "--hold-until-decidable") == 0) {
            gRLHoldUntilDecidable = 1;
        } else if (strcmp(argv[i], "--max-hold") == 0 && i + 1 < argc) {
            // Clamp no fatal: un valor absurdo avisa y se recorta, el juego sigue.
            int n = atoi(argv[++i]);
            if (n < 1) {
                fprintf(stderr, "[rl_state] --max-hold %d fuera de rango, se usa 1\n", n);
                n = 1;
            } else if (n > 600) {
                fprintf(stderr, "[rl_state] --max-hold %d fuera de rango, se usa 600\n", n);
                n = 600;
            }
            gRLMaxHold = (uint32_t) n;
            sRLMaxHoldGiven = 1;
        } else if (strcmp(argv[i], "--air-hold") == 0 && i + 1 < argc) {
            // Hueco de decision en el aire. 0 = desactivado (aguantar hasta
            // aterrizar). Clamp no fatal, mismo estilo que --max-hold.
            int n = atoi(argv[++i]);
            if (n < 0) {
                fprintf(stderr, "[rl_state] --air-hold %d fuera de rango, se usa 0 (desactivado)\n", n);
                n = 0;
            } else if (n > 600) {
                fprintf(stderr, "[rl_state] --air-hold %d fuera de rango, se usa 600\n", n);
                n = 600;
            }
            gRLAirHold = (uint32_t) n;
            sRLAirHoldGiven = 1;
        } else if (strcmp(argv[i], "--spawn-x") == 0 && i + 1 < argc) {
            gSpawnX = spawn_clamp_coord("--spawn-x", (f32) atof(argv[++i]));
            sSpawnHasX = 1;
        } else if (strcmp(argv[i], "--spawn-y") == 0 && i + 1 < argc) {
            gSpawnY = spawn_clamp_coord("--spawn-y", (f32) atof(argv[++i]));
            gSpawnHasY = 1;
        } else if (strcmp(argv[i], "--spawn-z") == 0 && i + 1 < argc) {
            gSpawnZ = spawn_clamp_coord("--spawn-z", (f32) atof(argv[++i]));
            sSpawnHasZ = 1;
        } else if (strcmp(argv[i], "--spawn-yaw") == 0 && i + 1 < argc) {
            // grados -> unidades de angulo s16 de N64 (65536 por vuelta)
            f32 deg = fmodf((f32) atof(argv[++i]), 360.0f);
            gSpawnYaw = (s16) (s32) (deg * 65536.0f / 360.0f);
        } else if (strcmp(argv[i], "--enemy") == 0 && i + 1 < argc) {
            enemy_override_parse(argv[++i]);
        }
    }

    // --max-hold por si solo no hace nada: el hold lo enciende --hold-until-decidable.
    if (sRLMaxHoldGiven && !gRLHoldUntilDecidable) {
        fprintf(stderr, "[rl_state] --max-hold no tiene efecto sin --hold-until-decidable\n");
    }

    // --air-hold tampoco: el hueco aereo solo existe dentro del hold.
    if (sRLAirHoldGiven && !gRLHoldUntilDecidable) {
        fprintf(stderr, "[rl_state] --air-hold no tiene efecto sin --hold-until-decidable\n");
    }

    // Si el hueco aereo es mas grande que el tope duro, el tope gana siempre
    // (ambos terminos se OR-ean en rl_hold_reason()): el hueco nunca se alcanza.
    if (gRLHoldUntilDecidable && gRLAirHold > gRLMaxHold) {
        fprintf(stderr, "[rl_state] --air-hold %u > --max-hold %u: gana el mas restrictivo "
                        "(maxHold), el hueco aereo nunca se alcanza\n",
                (unsigned) gRLAirHold, (unsigned) gRLMaxHold);
    }

    // El override solo se activa con X y Z; Y es opcional (auto-floor)
    if (sSpawnHasX && sSpawnHasZ) {
        gSpawnOverride = 1;
        fprintf(stderr, "[spawn] override activo: x=%f z=%f y=%s yaw=%d\n", (double) gSpawnX,
                (double) gSpawnZ, gSpawnHasY ? "explicita" : "auto-floor", (int) gSpawnYaw);
    } else if (sSpawnHasX || sSpawnHasZ || gSpawnHasY) {
        fprintf(stderr, "[spawn] se ignora el override: hacen falta al menos --spawn-x y --spawn-z\n");
        gSpawnHasY = 0;
    }

    main_func();
    return 0;
}
#endif
