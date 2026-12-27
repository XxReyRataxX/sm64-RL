# Visión de arquitectura — contexto compartido entre agentes

**Lee este documento si la tarea toca: la interfaz de algoritmos (ST-77), el
diseño de agentes RL, orquestación entre agentes, o logging/métricas de
entrenamiento.** No hace falta leerlo para tareas de build, UI genérica o
bugs puntuales que no toquen estos temas.

## Objetivo final (no se implementa todo de golpe)

- Un **agente orquestador** de alto nivel que decide, según la situación del
  nivel, a qué sub-agente especializado delegar la acción (p.ej. combate vs.
  esquivar obstáculos vs. navegación). En una primera versión el orquestador
  es una heurística simple basada en el estado del juego, no un modelo
  entrenado — eso es trabajo futuro, no del sprint actual.
- Cada sub-agente (y el propio orquestador) implementa una **interfaz común
  intercambiable de algoritmo** (esto es ST-77): `predict(obs) -> action`,
  `train()`, `save()/load()`. El algoritmo concreto (PPO, DQN, ...) es un
  detalle de implementación detrás de esa interfaz, nunca algo hardcodeado
  en el resto del sistema.
- `killer` es un **placeholder** hoy: a futuro será un agente entrenado para
  combate. Habrá más agentes especializados (esquivar obstáculos, navegación,
  etc.) siguiendo el mismo patrón de interfaz.

## Qué implica para cada lado del proyecto

- **C / bridge (`sm64-c-expert`):** cualquier dato de estado nuevo expuesto a
  Python debe pensarse como genérico y reutilizable por cualquier
  agente/algoritmo — no atado a un caso concreto. Los hooks de logging por
  step (posición, acción, recompensa) que se añadan para poder generar
  gráficos y heatmaps después deben exponerse de forma genérica, no ligados
  a un agente en particular.
- **Java/JavaFX (`javafx-expert`):** el launcher debe poder seleccionar, por
  agente, qué algoritmo/modelo usar (pensar la UI con esa granularidad en
  mente desde ya), aunque por ahora solo exista un agente real en uso.
- **Jira (`jira-commenter`):** si el ticket menciona agentes, algoritmos u
  orquestación, este documento da el contexto para resumir los cambios con
  coherencia respecto al objetivo final.

## Corto plazo — cómo se trabaja de verdad

Las tareas inmediatas son pequeñas: probar un algoritmo concreto en un
agente concreto, y poder ver cómo entrena (datos, gráficos, heatmaps de
posición, curvas de recompensa). Cada tarea pequeña debe diseñarse para que
encaje después en la arquitectura de arriba, pero **sin sobre-ingeniería
prematura**: no construir el orquestador ni múltiples agentes todavía.
