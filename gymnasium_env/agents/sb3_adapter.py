"""
Adaptador genérico de Stable-Baselines3 (ST-77).

Envuelve cualquier algoritmo de SB3 (PPO, DQN, A2C...) detrás de la interfaz
`Algorithm`, para que `runner.py` pueda entrenar/ejecutar cualquier agente
con cualquier algoritmo sin saber cuál es. El algoritmo concreto es un
parámetro (`algo_cls`), nunca algo cableado a mano: añadir uno nuevo es
pasar otra clase de SB3, no escribir una función `run_xxx` por combinación.
"""
from __future__ import annotations

from typing import Any

import gymnasium as gym

from gymnasium_env.agents.base import Algorithm


class SB3Algorithm(Algorithm):
    """Adapta cualquier clase de algoritmo de Stable-Baselines3 (PPO, DQN...).

    `algo_cls` es la CLASE de SB3 (p.ej. `stable_baselines3.PPO`), no una
    instancia ya construida: este adaptador la instancia con `policy`, `env`
    y `**algo_kwargs`.
    """

    def __init__(self, algo_cls: type, env: gym.Env,
                 policy: str = 'MlpPolicy', **algo_kwargs: Any) -> None:
        self._algo_cls = algo_cls
        self._env      = env
        self._model    = algo_cls(policy, env=env, **algo_kwargs)

    def predict(self, obs: Any) -> Any:
        action, _state = self._model.predict(obs, deterministic=True)
        return action

    def learn(self, total_timesteps: int) -> None:
        self._model.learn(total_timesteps=total_timesteps)

    def save(self, path: str) -> None:
        self._model.save(path)

    def load(self, path: str) -> None:
        self._model = self._algo_cls.load(path, env=self._env)
