"""
runner — Punto de entrada que une el launcher JavaFX con el lado Python.

Es la frontera Java ↔ Python, y nada más: aquí NO vive ninguna política ni
ninguna recompensa. El launcher (java/LevelSelector.java) lanza UN proceso:

    python3 -u -m gymnasium_env.runner \
        --binary /ruta/build/us_pc/sm64.us \
        --shm-prefix rl_1732556000 --instances 4 \
        --level 9 --star 1 --speed 1.0 [--render] \
        --algo connect --mode train \
        [--spawn-mode fixed --spawn 1000,,1000,90 --spawn -5694,,5600,180]

...y este runner lanza y es dueño de las N instancias del juego. Java NO toca
nunca el binario en modo RL: si lo hiciera, la propiedad del proceso quedaría
partida entre los dos lados y nadie podría garantizar la limpieza de la shm y
los semáforos. Cada instancia usa su propio nombre POSIX `<shm-prefix>_<i>`;
dos instancias con el mismo nombre no arrancan (`sem_open` con `O_EXCL`).

De lo que se encarga:
  - traducir los flags de la UI a la configuración de la conexión
  - repartir un nombre POSIX único por instancia
  - ser dueño del ciclo de vida de los juegos y cerrarlos limpio en SIGTERM
    (el botón "Stop all"), para no dejar shm ni semáforos huérfanos
  - escribir por stdout lo que la terminal del launcher muestra

Salida por stdout, en dos canales sobre el mismo flujo:
  - líneas de texto normales  → se muestran tal cual en la terminal de la UI
  - líneas `@@{json}`         → eventos que la UI parsea
        @@{"ev":"start","instances":4,"algo":"connect"}
        @@{"ev":"ready","inst":0,"shm":"rl_1732556000_0"}
        @@{"ev":"in_level","inst":0,"warmup":169,"pos":[-6558.0,0.0,6464.0]}
        @@{"ev":"state","inst":0,"frame":1200,"pos":[...],"coins":3}
        @@{"ev":"instance_done","inst":0,"frames":3000,"fps":30.1}
        @@{"ev":"error","inst":0,"msg":"..."}
        @@{"ev":"done","stopped":false}

Códigos de salida: 0 ok · 1 error de ejecución · 2 error de uso/entorno.
"""
from __future__ import annotations

import argparse
import importlib
import json
import os
import signal
import sys
import threading
import time
from functools import partial
from collections.abc import Callable

from gymnasium_env.envs.sm64_connection import SM64Connection

# ---------------------------------------------------------------------------
# Spawn overrides — flags que cablean --spawn-* del binario C a la línea de
# comandos de cada instancia. El binario acepta `--spawn-x`, `--spawn-y`
# (opcional: si falta, se calcula con find_floor), `--spawn-z` y `--spawn-yaw`
# (grados). Aquí decidimos QUÉ coordenadas usa cada instancia; los flags en sí
# son transparentes para este archivo, solo se concatenan a `extra_args`.
# ---------------------------------------------------------------------------

# Rango s16: el C acaba metiendo las coords en short, así que valores fuera de
# [-32767, 32767] se truncan. Clampeamos antes y avisamos para que no haya
# sorpresas de "el spawn no era donde yo pedí".
_S16_MIN, _S16_MAX = -32767, 32767

# ---------------------------------------------------------------------------
# Enemy overrides — flags `--enemy TYPE,IDX,X,Z` que el binario C acumula en
# `gEnemyOverrides` (máx 32, ver ENEMY_OVERRIDE_MAX en enemy_override.h). La Y
# siempre se resuelve con find_floor() en el C: queremos que el enemigo caiga
# al suelo en todos los casos, así que ya no se expone. X y Z se clampean a s16
# como los spawns.
# ---------------------------------------------------------------------------
_ENEMY_TYPES = ('goomba', 'spawner', 'bobomb', 'bobomb_still', 'koopa')
_ENEMY_OVERRIDE_MAX = 32   # Debe coincidir con el ENEMY_OVERRIDE_MAX del C.


def _parse_enemy(raw: str) -> tuple[str, int, float, float]:
    """Parsea "TYPE,IDX,X,Z". La Y se calcula en el C con find_floor()."""
    parts = raw.split(',')
    if len(parts) != 4:
        raise argparse.ArgumentTypeError(
            f'--enemy espera 4 campos "TYPE,IDX,X,Z", recibí {len(parts)}: {raw!r}')
    kind = parts[0].strip().lower()
    if kind not in _ENEMY_TYPES:
        raise argparse.ArgumentTypeError(
            f'--enemy tipo desconocido {kind!r}; válidos: {", ".join(_ENEMY_TYPES)}')
    try:
        idx = int(parts[1])
    except ValueError as exc:
        raise argparse.ArgumentTypeError(
            f'--enemy IDX no es entero: {raw!r}') from exc
    if idx < 0:
        raise argparse.ArgumentTypeError(
            f'--enemy IDX debe ser >= 0: {raw!r}')
    try:
        x = float(parts[2])
        z = float(parts[3])
    except ValueError as exc:
        raise argparse.ArgumentTypeError(
            f'--enemy X/Z no numérico: {raw!r}') from exc
    return (kind, idx, x, z)


def _parse_enemy_set(raw: str) -> tuple[int, tuple[str, int, float, float]]:
    """Parsea "IDX_INST:TYPE,IDX,X,Z"."""
    if ':' not in raw:
        raise argparse.ArgumentTypeError(
            f'--enemy-set espera "IDX_INST:TYPE,IDX,X,Z", falta ":" en {raw!r}')
    head, rest = raw.split(':', 1)
    try:
        inst = int(head)
    except ValueError as exc:
        raise argparse.ArgumentTypeError(
            f'--enemy-set IDX_INST no es entero en {raw!r}') from exc
    if inst < 0:
        raise argparse.ArgumentTypeError(
            f'--enemy-set IDX_INST debe ser >= 0: {raw!r}')
    return (inst, _parse_enemy(rest))


def _enemy_to_cli(kind: str, idx: int, x: float, z: float) -> list[str]:
    """Convierte un override a "--enemy TYPE,IDX,X,Z" para el binario."""
    x = _clamp_s16(x, 'enemy-x')
    z = _clamp_s16(z, 'enemy-z')
    return ['--enemy', f'{kind},{idx},{x:.3f},{z:.3f}']


def _enemy_to_json(kind: str, idx: int, x: float, z: float) -> dict:
    """Representación compacta para el evento @@ready."""
    return {
        'type': kind, 'idx': idx,
        'x': round(x, 2),
        'z': round(z, 2),
    }


def enemy_args_for(idx: int, args: argparse.Namespace) -> tuple[list[str], list[dict]]:
    """Construye los flags `--enemy` para la instancia idx y su vista JSON.

    Combina los `--enemy` comunes (aplican a todas) con los `--enemy-set`
    específicos de esta instancia. Cap duro en ENEMY_OVERRIDE_MAX: si se pasa,
    se queda con los primeros N y se avisa.
    """
    common: list = list(getattr(args, 'enemy', []) or [])
    per_inst: list = [spec for (i, spec) in (getattr(args, 'enemy_set', []) or [])
                      if i == idx]
    combined = common + per_inst
    if len(combined) > _ENEMY_OVERRIDE_MAX:
        log(f'[warn] instancia {idx}: {len(combined)} overrides de enemigo, '
            f'tope es {_ENEMY_OVERRIDE_MAX}; se descartan los últimos '
            f'{len(combined) - _ENEMY_OVERRIDE_MAX}')
        combined = combined[:_ENEMY_OVERRIDE_MAX]

    cli: list[str] = []
    jsonified: list[dict] = []
    for spec in combined:
        cli += _enemy_to_cli(*spec)
        jsonified.append(_enemy_to_json(*spec))
    return cli, jsonified


def _clamp_s16(v: float, name: str) -> float:
    """Clampa a rango s16 y avisa; el C lo haría igual pero en silencio."""
    if v < _S16_MIN or v > _S16_MAX:
        clamped = max(_S16_MIN, min(_S16_MAX, v))
        log(f'[warn] {name}={v} fuera de rango s16, clampeado a {clamped}')
        return clamped
    return v


def _parse_spawn(raw: str) -> tuple[float, float | None, float, float]:
    """Parsea "X,Y,Z,YAW" con Y opcional (campo vacío → auto-floor)."""
    parts = raw.split(',')
    if len(parts) != 4:
        raise argparse.ArgumentTypeError(
            f'--spawn espera 4 campos "X,Y,Z,YAW" (Y puede ir vacía), '
            f'recibí {len(parts)}: {raw!r}')
    try:
        x = float(parts[0])
        y = float(parts[1]) if parts[1].strip() else None
        z = float(parts[2])
        yaw = float(parts[3])
    except ValueError as exc:
        raise argparse.ArgumentTypeError(f'--spawn con valor no numérico: {raw!r}') from exc
    return (x, y, z, yaw)


def _spawn_to_cli(x: float, y: float | None, z: float, yaw: float) -> list[str]:
    """Convierte una tupla (X, Y, Z, YAW) en los flags que entiende el C.

    Y a None se omite: el binario llama a find_floor() cuando falta --spawn-y,
    que es lo que querremos casi siempre (no hace falta saber la altura del
    suelo desde Python).
    """
    x = _clamp_s16(x, 'spawn-x')
    z = _clamp_s16(z, 'spawn-z')
    out = ['--spawn-x', f'{x:.3f}', '--spawn-z', f'{z:.3f}',
           '--spawn-yaw', f'{yaw:.3f}']
    if y is not None:
        y = _clamp_s16(y, 'spawn-y')
        out += ['--spawn-y', f'{y:.3f}']
    return out


def spawn_args_for(
    idx: int, args: argparse.Namespace,
) -> tuple[list[str], tuple[float, float | None, float, float] | None]:
    """Decide el spawn de la instancia `idx` y devuelve (flags_cli, tupla).

    El reparto depende del modo:
      - default → nada; mantener el warp por defecto del juego
      - fixed   → round-robin sobre --spawn (K spawns, N instancias)
    """
    mode = args.spawn_mode
    if mode == 'default':
        return [], None

    if mode == 'fixed':
        # La validación de "hay al menos uno" ya se hizo en preflight; aquí nos
        # limitamos a repartirlos.
        spawns = args.spawn
        tup = spawns[idx % len(spawns)]
        return _spawn_to_cli(*tup), tup

    return [], None

# ---------------------------------------------------------------------------
# Eventos / log — un solo lock para que los hilos no entrelacen líneas.
# ---------------------------------------------------------------------------
_OUT_LOCK = threading.Lock()


def emit(ev: str, **fields) -> None:
    """Escribe un evento legible por la UI (línea `@@` + JSON compacto)."""
    payload = {'ev': ev}
    payload.update(fields)
    line = '@@' + json.dumps(payload, separators=(',', ':'))
    with _OUT_LOCK:
        sys.stdout.write(line + '\n')
        sys.stdout.flush()


def log(msg: str) -> None:
    """Escribe una línea de texto plano para la terminal del launcher."""
    with _OUT_LOCK:
        sys.stdout.write(msg + '\n')
        sys.stdout.flush()


def _pos(s: dict) -> list:
    return [round(s['pos0'], 1), round(s['pos1'], 1), round(s['pos2'], 1)]


# ---------------------------------------------------------------------------
# --algo connect — comprobación del puente, sin política
# ---------------------------------------------------------------------------

def run_connect(idx: int, args: argparse.Namespace, stop: threading.Event) -> None:
    """Abre el puente, espera a que cargue el nivel y lo mantiene vivo.

    No decide nada: manda input neutro (`actionBits = 0`) frame a frame. Eso no
    es una política, es lo que hace falta para que el juego no se quede parado:
    en modo --state-sync el juego avanza solo cuando recibe una acción, así que
    "mantener la conexión abierta" obliga a contestar cada frame.

    Sirve para que el botón Launch haga algo observable mientras no haya
    algoritmo, y como diagnóstico de C ↔ Python ↔ Java cuando algo falle.
    """
    shm_name = f'{args.shm_prefix}_{idx}'
    spawn_cli, spawn_tuple = spawn_args_for(idx, args)
    enemy_cli, enemy_json = enemy_args_for(idx, args)
    extra = ['--level', str(args.level),
             '--star',  str(args.star),
             '--speed', f'{args.speed:.1f}'] + spawn_cli + enemy_cli
    if getattr(args, 'no_music', False):
        extra.append('--no-music')
    conn = SM64Connection(
        shm_name=shm_name,
        game_binary=args.binary,
        extra_args=extra,
        no_render=not args.render,
        timeout=args.step_timeout,
        hold_until_decidable=getattr(args, 'hold_until_decidable', False),
        max_hold=getattr(args, 'max_hold', 12),
        air_hold=getattr(args, 'air_hold', 4),
        speed=args.speed,
    )

    # El finally no es opcional: sin el close() se queda vivo el proceso del
    # juego (y su shm y sus semáforos) en cuanto algo lance aquí dentro.
    try:
        conn.launch()
        # Incluir el spawn en `ready` ayuda a depurar desde la UI qué
        # instancia arrancó dónde; None en Y significa auto-floor (lo resolvió
        # el C con find_floor), no un dato que falte.
        ready_fields: dict = {'inst': idx, 'shm': shm_name}
        if spawn_tuple is not None:
            x, y, z, yaw = spawn_tuple
            ready_fields['spawn'] = [round(x, 2), y if y is None else round(y, 2),
                                     round(z, 2), round(yaw, 2)]
        if enemy_json:
            ready_fields['enemies'] = enemy_json
        emit('ready', **ready_fields)
        log(f'[inst {idx}] shm={shm_name} nivel={args.level} estrella={args.star}')

        s = conn.wait_for_level(args.warmup_max_steps)
        emit('in_level', inst=idx, frame=s['frame'],
             warmup=conn.warmup_steps, pos=_pos(s))
        log(f'[inst {idx}] nivel cargado en {conn.warmup_steps} frames '
            f'(health=0x{s["health"]:04x})')

        frames = 0
        t0 = time.monotonic()
        while not stop.is_set():
            if args.max_steps > 0 and frames >= args.max_steps:
                break
            conn.send_action(0)          # input neutro
            s = conn.wait_state()
            frames += 1
            if args.report_every > 0 and frames % args.report_every == 0:
                emit('state', inst=idx, frame=s['frame'], pos=_pos(s),
                     coins=s['numCoins'], health=s['health'],
                     action=f'0x{s["action"]:08x}')

        emit('instance_done', inst=idx, frames=frames,
             fps=round(frames / max(time.monotonic() - t0, 1e-6), 1))
    finally:
        conn.close()


# ---------------------------------------------------------------------------
# --algo ppo/dqn/... — entrenamiento genérico vía la interfaz Algorithm (ST-77)
# ---------------------------------------------------------------------------

# Nombre de --algo -> (módulo, clase) de Stable-Baselines3. Importación
# perezosa (dentro de run_training): así "--algo connect" no paga el coste de
# cargar torch, y añadir un algoritmo nuevo es una entrada aquí, no una
# función run_xxx por combinación agente/algoritmo.
_SB3_ALGO_CLASSES = {
    'ppo': ('stable_baselines3', 'PPO'),
    'dqn': ('stable_baselines3', 'DQN'),
}


def run_training(algo_name: str, idx: int, args: argparse.Namespace,
                  stop: threading.Event) -> None:
    """Entrena/ejecuta `--env` con el algoritmo `algo_name` vía SB3Algorithm.

    Agente (qué entorno) y algoritmo (cómo aprende) son ejes independientes:
    el entorno lo decide `--env` (registrado en gymnasium_env/__init__.py vía
    `gymnasium.register`), el algoritmo lo decide esta función a través de
    `_SB3_ALGO_CLASSES`. Esta función es la misma para cualquier combinación;
    no hay una función por algoritmo.
    """
    import gymnasium as gym
    from stable_baselines3.common.monitor import Monitor

    from gymnasium_env.agents import SB3Algorithm

    mod_name, cls_name = _SB3_ALGO_CLASSES[algo_name]
    algo_cls = getattr(importlib.import_module(mod_name), cls_name)

    shm_name = f'{args.shm_prefix}_{idx}'
    env = gym.make(args.env, shm_name=shm_name, game_binary=args.binary,
                    render_mode='human' if args.render else None,
                    warmup_max_steps=args.warmup_max_steps)

    # Monitor + TensorBoard son genéricos: cualquier combinación agente/algoritmo
    # cae en la misma carpeta de logs, da igual qué `--env`/`--algo` se use.
    run_log_dir = os.path.join(args.log_dir, args.shm_prefix)
    os.makedirs(run_log_dir, exist_ok=True)
    env = Monitor(env, filename=os.path.join(run_log_dir, f'{algo_name}_{idx}'))

    try:
        emit('ready', inst=idx, shm=shm_name)
        log(f'[inst {idx}] shm={shm_name} env={args.env} algo={algo_name} '
            f'logs={run_log_dir}')

        alg = SB3Algorithm(algo_cls, env, verbose=1, tensorboard_log=run_log_dir)
        if args.mode == 'train':
            alg.learn(total_timesteps=args.timesteps)
        else:
            # TODO: convención de ruta de checkpoint para --mode eval (tarea
            # futura; aún no decidido dónde se guardan/cargan los modelos).
            raise NotImplementedError(
                '--mode eval todavía no está implementado para --algo ppo/dqn')

        emit('instance_done', inst=idx, algo=algo_name, mode=args.mode)
    finally:
        env.close()


ALGOS: dict[str, Callable[[int, argparse.Namespace, threading.Event], None]] = {
    'connect': run_connect,
    'ppo':     partial(run_training, 'ppo'),
    'dqn':     partial(run_training, 'dqn'),
}


# ---------------------------------------------------------------------------
# Ciclo de vida de una instancia
# ---------------------------------------------------------------------------

def run_instance(idx: int, args: argparse.Namespace, stop: threading.Event) -> None:
    try:
        ALGOS[args.algo](idx, args, stop)
    except Exception as exc:                      # noqa: BLE001
        # Una instancia que muere no debe tumbar a las demás, pero sí tiene que
        # verse en la UI: un fallo silencioso aquí parece "va muy lento".
        emit('error', inst=idx, msg=f'{type(exc).__name__}: {exc}')
        log(f'[inst {idx}] ERROR {type(exc).__name__}: {exc}')


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog='python -m gymnasium_env.runner',
        description='Lanza N instancias de SM64 y las conecta con el lado Python.',
    )
    p.add_argument('--env', default='gymnasium_env/Killer-v0',
                   help='ID del entorno Gymnasium sobre el que entrenar; parte '
                        'del contrato con Java, lo usará el algoritmo. '
                        '"connect" no lo usa: habla con la conexión directamente')
    p.add_argument('--binary', default='./build/us_pc/sm64.us',
                   help='binario del juego (make version=us)')
    p.add_argument('--shm-prefix', default=None,
                   help='prefijo de los nombres POSIX; cada instancia usa '
                        '<prefijo>_<i> (por defecto rl_<timestamp>)')
    p.add_argument('--instances', type=int, default=1)
    p.add_argument('--level', default='9', help='nivel (9 = Bob-omb Battlefield)')
    p.add_argument('--star',  type=int, default=1)
    p.add_argument('--speed', type=float, default=1.0,
                   help='multiplicador de velocidad del juego; es lo que manda '
                        'en el throughput (1.0 ≈ 30 fps, 10.0 ≈ 300 fps)')
    p.add_argument('--render', action='store_true',
                   help='abre la ventana del juego (por defecto headless)')
    p.add_argument('--no-music', action='store_true',
                   help='silencia la música y jingles del juego (SFX intactos); '
                        'se reenvía al binario como --no-music')
    p.add_argument('--algo', default='connect', choices=sorted(ALGOS),
                   help='qué ejecutar; "connect" solo mantiene el puente vivo')
    p.add_argument('--mode', default='train', choices=['train', 'eval'],
                   help='metadato: se propaga a los eventos, lo usará el algoritmo')
    p.add_argument('--episodes', type=int, default=0,
                   help='parte del contrato con Java, para los algoritmos; '
                        '"connect" no lo usa')
    p.add_argument('--timesteps', type=int, default=100_000,
                   help='total_timesteps de entrenamiento para --algo ppo/dqn '
                        '(--mode train); "connect" no lo usa')
    p.add_argument('--log-dir', default='logs/runs',
                   help='carpeta para los logs de Monitor/TensorBoard de '
                        '--algo ppo/dqn (una subcarpeta por --shm-prefix); '
                        '"connect" no lo usa')
    p.add_argument('--max-steps', type=int, default=0,
                   help='frames por instancia; <= 0 significa hasta "Stop all"')
    p.add_argument('--warmup-max-steps', type=int, default=1800,
                   help='tope de frames esperando a que cargue el nivel')
    p.add_argument('--report-every', type=int, default=300,
                   help='frames entre eventos "state"; 0 los desactiva')
    p.add_argument('--step-timeout', type=float, default=2.0,
                   help='segundos de espera por frame antes de dar el juego '
                        'por colgado')

    # Frame skip — se reenvian al binario; sin --hold-until-decidable el juego
    # publica un estado por frame, igual que antes de que existiera el flag.
    p.add_argument('--hold-until-decidable', action='store_true',
                   help='el juego mantiene la accion y solo publica cuando Mario '
                        'esta en un punto de decision (o se agota --max-hold)')
    p.add_argument('--max-hold', type=int, default=12,
                   help='tope de frames que se mantiene una accion con '
                        '--hold-until-decidable (clamp 1..600 en el binario)')
    p.add_argument('--air-hold', type=int, default=4,
                   help='hueco de decision en el aire: publica cada N frames de '
                        'vuelo para que el agente pueda hacer dive / ground pound / '
                        'patada aerea. 0 = desactivado (aguantar hasta aterrizar). '
                        'Solo tiene efecto con --hold-until-decidable')

    # Spawn overrides — todos opcionales; sin --spawn-mode se mantiene el warp
    # por defecto del juego. Ver `spawn_args_for()` para el reparto.
    p.add_argument('--spawn-mode', default='default',
                   choices=['default', 'fixed'],
                   help='cómo repartir el spawn entre instancias; default = '
                        'sin override')
    p.add_argument('--spawn', action='append', type=_parse_spawn, default=[],
                   metavar='X,Y,Z,YAW',
                   help='spawn concreto (repetible); Y vacía = auto-floor, '
                        'YAW en grados. En modo fixed se reparten round-robin')

    # Enemy overrides — se reenvían como --enemy al binario (acumula hasta
    # ENEMY_OVERRIDE_MAX=32 por instancia). Ver `enemy_args_for()`.
    p.add_argument('--enemy', action='append', type=_parse_enemy, default=[],
                   metavar='TYPE,IDX,X,Z',
                   help='override común aplicado a TODAS las instancias '
                        '(repetible). La Y la calcula el C con find_floor(). '
                        f'Tipos: {", ".join(_ENEMY_TYPES)}')
    p.add_argument('--enemy-set', action='append', type=_parse_enemy_set, default=[],
                   metavar='IDX_INST:TYPE,IDX,X,Z',
                   help='override de enemigo específico para la instancia '
                        'IDX_INST (repetible). Se añade a los --enemy comunes')
    return p


def preflight(args: argparse.Namespace) -> None:
    """Comprueba lo que, si falla, falla mejor aquí que a medio run.

    Acumula TODOS los problemas antes de abortar: si faltan a la vez las
    dependencias y el binario, enseñar solo el primero obliga a dos rondas de
    "arreglar, relanzar, descubrir el siguiente".
    """
    problems: list[str] = []

    try:
        import posix_ipc  # noqa: F401
    except ImportError:
        problems.append('falta el módulo posix_ipc  →  pip install posix-ipc')

    if not os.path.isfile(args.binary):
        problems.append(f'no existe el binario del juego: {args.binary}'
                        '  →  make version=us')
    elif not os.access(args.binary, os.X_OK):
        problems.append(f'el binario no es ejecutable: {args.binary}'
                        f'  →  chmod +x {args.binary}')
    if args.instances < 1:
        problems.append('--instances tiene que ser >= 1')

    # Validación cruzada de spawn: queremos que un error de configuración salte
    # aquí y no a medio run cuando ya hay procesos vivos.
    if args.spawn_mode == 'fixed' and not args.spawn:
        problems.append('--spawn-mode fixed requiere al menos un --spawn X,Y,Z,YAW')

    # Enemy overrides: los --enemy-set apuntan a instancias reales
    for (inst, _spec) in (getattr(args, 'enemy_set', []) or []):
        if inst >= args.instances:
            problems.append(
                f'--enemy-set apunta a la instancia {inst} pero sólo hay '
                f'{args.instances} (índices 0..{args.instances - 1})')

    if problems:
        raise SystemExit('\n'.join(f'[error] {p}' for p in problems))


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    if args.shm_prefix is None:
        args.shm_prefix = f'rl_{int(time.time())}'

    try:
        preflight(args)
    except SystemExit as exc:
        msg = str(exc)
        log(msg)
        emit('error', msg=msg.replace('\n', ' '))
        return 2

    stop = threading.Event()

    def on_signal(signum, _frame):
        # SIGTERM es la vía normal de parada: el botón "Stop all" del launcher.
        # Solo marcamos el flag; cada hilo cierra su conexión, y close() hace
        # terminate() del juego, que a su vez limpia su shm y sus semáforos en
        # su handler de SIGTERM. Matar esto a lo bruto dejaría objetos POSIX
        # huérfanos y el run siguiente arrancaría desincronizado.
        log(f'[runner] señal {signum} recibida: parando instancias…')
        stop.set()

    signal.signal(signal.SIGTERM, on_signal)
    signal.signal(signal.SIGINT, on_signal)

    log(f'[runner] algo={args.algo} instancias={args.instances} '
        f'modo={args.mode} nivel={args.level} estrella={args.star} '
        f'speed={args.speed:.1f}× render={args.render} '
        f'hold={"on" if args.hold_until_decidable else "off"}'
        f'{f" max_hold={args.max_hold} air_hold={args.air_hold}" if args.hold_until_decidable else ""}')
    emit('start', instances=args.instances, algo=args.algo, mode=args.mode,
         shm_prefix=args.shm_prefix)

    threads = [
        threading.Thread(target=run_instance, args=(i, args, stop),
                         name=f'inst-{i}', daemon=True)
        for i in range(args.instances)
    ]
    for t in threads:
        t.start()

    try:
        # join con timeout en bucle: un join() a secas no se despierta con
        # señales y dejaría el Ctrl+C sin efecto.
        while any(t.is_alive() for t in threads):
            for t in threads:
                t.join(timeout=0.2)
    except KeyboardInterrupt:
        stop.set()

    # Margen para que los hilos corran su finally (cada close() espera hasta 3s
    # a que el juego muera limpio).
    deadline = time.monotonic() + 10.0
    for t in threads:
        t.join(timeout=max(deadline - time.monotonic(), 0.1))

    emit('done', stopped=stop.is_set())
    log('[runner] terminado')
    return 0


if __name__ == '__main__':
    sys.exit(main())
