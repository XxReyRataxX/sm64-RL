"""
Entorno Gymnasium para el agente Killer de SM64 (Bob-omb Battlefield).
Objetivo: eliminar enemigos.

Action space - MultiDiscrete([9, 2, 2, 3]) = 108 acciones
  dim 0: stick     - 9 direcciones (neutro + 8 direcciones)
  dim 1: saltar    - A (0/1)
  dim 2: atacar    - B (0/1)
  dim 3: camara    - 0 ninguna / 1 izquierda / 2 derecha

Observation space - Dict:
  mario                : Box(16,) float32 ~ [-10, 10]
    pos/10000 (3), vel/100 (3), forwardVel/100 (1),
    sin(yaw), cos(yaw),
    coins/100, health/0x880, isDead, starCollected, inLevel, inAir,
    frame/10000
  polar_grid           : Box(8, 3, 4) uint32    (rejilla polar de enemigos)
  dist_to_nearest_enemy: Box() float32 [0, 2000]
  num_enemies_in_radius: Box() uint32
"""
import gymnasium as gym
import numpy as np
from gymnasium import spaces

from gymnasium_env.envs.sm64_connection import (
    RL_POLAR_RADIUS_MAX,
    RL_POLAR_RINGS,
    RL_POLAR_SECTORS,
    RL_POLAR_TYPES,
    SM64Connection,
    polar_grid,
)

MARIO_OBS_DIM = 16

DEFAULT_MAX_EPISODE_STEPS = 3000   # env steps


def _norm_angle_s16(angle: int):
    """angulo s16 -> (sin, cos) en [-1, 1]."""
    rad = angle * (2 * np.pi / 65536.0)
    return np.sin(rad), np.cos(rad)


def _mario_vec(s: dict) -> np.ndarray:
    yaw_sin, yaw_cos = _norm_angle_s16(s['faceAngle1'])
    return np.asarray([
        s['pos0'] / 10000.0, s['pos1'] / 10000.0, s['pos2'] / 10000.0,
        s['vel0'] / 100.0,   s['vel1'] / 100.0,   s['vel2'] / 100.0,
        s['forwardVel'] / 100.0,
        yaw_sin, yaw_cos,
        float(s['numCoins']) / 100.0,
        float(s['health']) / 0x880,
        float(s['isDead']),
        float(s['starCollected']),
        float(s['inLevel']),
        float(s['inAir']),
        float(s['frame']) / 10000.0,
    ], dtype=np.float32)


def build_obs(s: dict) -> dict:
    return {
        'mario':                 _mario_vec(s),
        'polar_grid':            polar_grid(s),
        'dist_to_nearest_enemy': np.array(s['distToNearestEnemy'], dtype=np.float32),
        'num_enemies_in_radius': np.array(s['numEnemiesInRadius'], dtype=np.uint32),
    }


def _empty_obs() -> dict:
    """Observacion neutra para antes del primer reset()."""
    return {
        'mario':                 np.zeros(MARIO_OBS_DIM, dtype=np.float32),
        'polar_grid':            np.zeros(
            (RL_POLAR_SECTORS, RL_POLAR_RINGS, RL_POLAR_TYPES), dtype=np.uint32),
        'dist_to_nearest_enemy': np.array(RL_POLAR_RADIUS_MAX, dtype=np.float32),
        'num_enemies_in_radius': np.array(0, dtype=np.uint32),
    }


class SM64KillerEnv(gym.Env):
    metadata = {'render_modes': ['human'], 'render_fps': 30}

    def __init__(self, shm_name: str = 'rl0',
                 game_binary: str = './build/us_pc/sm64.us',
                 render_mode=None,
                 max_episode_steps: int = DEFAULT_MAX_EPISODE_STEPS,
                 warmup_max_steps: int = 1800):
        super().__init__()
        self.render_mode        = render_mode
        self._conn              = SM64Connection(shm_name=shm_name,
                                                 game_binary=game_binary)
        self._max_episode_steps = int(max_episode_steps)
        self._warmup_max_steps  = int(warmup_max_steps)

        self._prev_coins = 0
        self._steps      = 0
        self._last_obs   = _empty_obs()
        self._last_info  = {}

        # stick x saltar x atacar x camara
        self.action_space = spaces.MultiDiscrete([9, 2, 2, 3])
        # Rango finito - SB3 avisa si es +/-inf. Dejo margen (-10, 10) porque
        # las normalizaciones del vector Mario no son estrictas.
        self.observation_space = spaces.Dict({
            'mario': spaces.Box(
                low=-10.0, high=10.0,
                shape=(MARIO_OBS_DIM,), dtype=np.float32,
            ),
            'polar_grid': spaces.Box(
                low=0, high=np.iinfo(np.uint32).max,
                shape=(RL_POLAR_SECTORS, RL_POLAR_RINGS, RL_POLAR_TYPES),
                dtype=np.uint32,
            ),
            'dist_to_nearest_enemy': spaces.Box(
                low=0.0, high=float(RL_POLAR_RADIUS_MAX),
                shape=(), dtype=np.float32,
            ),
            'num_enemies_in_radius': spaces.Box(
                low=0, high=np.iinfo(np.uint32).max,
                shape=(), dtype=np.uint32,
            ),
        })

    # ------------------------------------------------------------------

    def reset(self, seed=None, options=None):
        super().reset(seed=seed)

        # Unica via fiable hoy: relanzar el proceso. El C no soporta "respawn"
        # del nivel, y tras un step() terminal queda bloqueado en sem_wait.
        self._conn.close()
        self._conn.launch()

        s = self._conn.wait_for_level(self._warmup_max_steps)

        self._steps      = 0
        self._prev_coins = s['numCoins']
        obs              = build_obs(s)
        info             = self._build_info(s)
        self._last_obs   = obs
        self._last_info  = info
        return obs, info

    def step(self, action):
        # TODO (ST-21): pendiente de reimplementar.
        #
        # El frame skip de numero fijo que habia aqui era incorrecto: casi
        # ninguna accion de Mario dura 1 frame, asi que mantener la accion N
        # frames fijos corta animaciones a medias (salto ~21 frames, punch
        # ~13-15, dive + dive_slide >50) y deja que el agente decida en
        # frames donde el juego ignora el input.
        #
        # Plan: repetir el input hasta que la accion termine, usando el campo
        # `action` que la shm ya publica:
        #     decidible = (action & ACT_GROUP_MASK) in {STATIONARY, MOVING}
        #              and not (action & ACT_FLAG_AIR)
        #              and not (action & ACT_FLAG_ATTACKING)
        # con un tope duro (~60 frames) porque hay estados que nunca cumplen
        # la condicion (muerte, warps, cutscenes) y en --state-sync el juego
        # se quedaria bloqueado en sem_wait.
        raise NotImplementedError('step() pendiente: ver TODO ST-21')

    def close(self):
        self._conn.close()

    def render(self):
        pass

    # ------------------------------------------------------------------

    def _compute_reward(self, s: dict) -> float:
        if s['starCollected']:
            return 1000.0
        if s['isDead']:
            return -100.0

        reward = -0.1  # penalizacion por frame

        coin_delta = s['numCoins'] - self._prev_coins
        if coin_delta > 0:
            reward += coin_delta * 10.0  # los enemigos dan monedas al morir

        return reward

    def _build_info(self, s: dict) -> dict:
        return {
            'frame':                 s['frame'],
            'pos':                   (s['pos0'], s['pos1'], s['pos2']),
            'health':                s['health'],
            'numCoins':              s['numCoins'],
            'isDead':                bool(s['isDead']),
            'starCollected':         bool(s['starCollected']),
            'inAir':                 bool(s['inAir']),
            'action':                hex(s['action']),
            'distToNearestEnemy':    s['distToNearestEnemy'],
            'numEnemiesInRadius':    s['numEnemiesInRadius'],
        }
