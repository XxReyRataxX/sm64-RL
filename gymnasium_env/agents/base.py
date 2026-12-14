"""
Interfaz común de algoritmo (ST-77).

Objetivo: cualquier agente (killer hoy; esquivar obstáculos, navegación...
mañana) se pueda entrenar/ejecutar con cualquier algoritmo (PPO, DQN, una
heurística...) sin que `runner.py` ni el resto del sistema sepan cuál es.
El agente concreto ya se selecciona hoy vía el id de Gymnasium (ver
`gymnasium_env/__init__.py`, `gymnasium.envs.registration.register`); esta
interfaz cubre el otro eje, el del algoritmo.

Ver `.claude/architecture-vision.md` para el objetivo final (orquestador +
agentes especializados) del que esta interfaz es la pieza base.
"""
from __future__ import annotations

import abc
from typing import Any


class Algorithm(abc.ABC):
    """Contrato que debe cumplir cualquier algoritmo para ser intercambiable.

    Una implementación concreta (p.ej. un adaptador sobre Stable-Baselines3)
    recibe el entorno Gymnasium ya construido — no decide qué agente es,
    solo cómo aprender a actuar en él.
    """

    @abc.abstractmethod
    def predict(self, obs: Any) -> Any:
        """obs -> action, en inferencia (sin entrenar)."""

    @abc.abstractmethod
    def learn(self, total_timesteps: int) -> None:
        """Entrena el algoritmo sobre su entorno durante N timesteps."""

    @abc.abstractmethod
    def save(self, path: str) -> None:
        """Guarda el estado/pesos entrenados en `path`."""

    @abc.abstractmethod
    def load(self, path: str) -> None:
        """Carga un estado/pesos previamente guardado desde `path`."""
