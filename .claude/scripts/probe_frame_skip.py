#!/usr/bin/env python3
"""Sondeo del frame skip (--hold-until-decidable / --max-hold).

Lanza UNA instancia headless del juego en Bob-omb Battlefield, espera a que
cargue el nivel y alterna A_BUTTON / neutro imprimiendo un log por publicacion
con `frame`, `dframe`, `framesHeld`, `action` y `publishReason` descodificado.

Para que vale: comprobar los tres criterios del frame skip sin lanzar el
entrenamiento entero.

  1. Un salto produce UNA SOLA publicacion, con framesHeld de ~15-25 frames, y
     la `action` devuelta es de suelo (no ACT_JUMP): el agente no vuelve a
     decidir hasta aterrizar.
  2. INVARIANTE dframe == framesHeld en TODOS los tics. Si falla, hay frames
     avanzando sin contabilizarse (el bug que mataria cualquier recompensa
     normalizada por frame).
  3. Con --max-hold 1 el log es equivalente a no tener frame skip:
     framesHeld == 1 y una publicacion por frame.

OJO con el input: el juego calcula `buttonPressed = button & (button ^
buttonDown)`, asi que A solo cuenta en la TRANSICION de suelto a pulsado. Con A
mantenido fijo Mario salta una vez y luego nada mas, lo que haria parecer roto
el frame skip cuando lo roto seria el sondeo. De ahi que se alterne A / neutro.

Uso:
    python3 .claude/scripts/probe_frame_skip.py [--max-hold 60] [--ticks 40]
                                                [--speed 20] [--star 1]
"""

import argparse
import os
import sys

# El script vive en .claude/scripts/, el paquete gymnasium_env en la raiz.
sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..')))

from gymnasium_env.envs.sm64_actions import encode_action                 # noqa: E402
from gymnasium_env.envs.sm64_connection import SM64Connection, PUB_DEAD   # noqa: E402
from gymnasium_env.envs.sm64_connection import (                          # noqa: E402
    PUB_DECIDABLE, PUB_DISABLED, PUB_MAXHOLD, PUB_NOT_IN_LEVEL, PUB_STAR,
)

# Nombres de bits de publishReason, para que el log se lea.
_PUB_BITS = [
    (PUB_DECIDABLE,    'DECIDABLE'),
    (PUB_DEAD,         'DEAD'),
    (PUB_STAR,         'STAR'),
    (PUB_NOT_IN_LEVEL, 'NOT_IN_LEVEL'),
    (PUB_MAXHOLD,      'MAXHOLD'),
    (PUB_DISABLED,     'DISABLED'),
]

# Acciones de suelo que esperamos ver al final de un salto. Son los IDs
# (action & 0x1FF) de include/sm64.h.
_GROUND_ACTIONS = {
    0x001: 'ACT_IDLE',
    0x002: 'ACT_START_SLEEPING',
    0x003: 'ACT_SLEEPING',
    0x004: 'ACT_WAKING_UP',
    0x008: 'ACT_SHIVERING',
    0x00C: 'ACT_STANDING_AGAINST_WALL',
    0x00D: 'ACT_COUGHING',
    0x020: 'ACT_BRAKING_STOP',
    0x021: 'ACT_BUTT_SLIDE_STOP',
    0x022: 'ACT_SLIDE_KICK_SLIDE_STOP',
    0x023: 'ACT_PUNCHING',
    0x030: 'ACT_JUMP_LAND_STOP',
    0x031: 'ACT_DOUBLE_JUMP_LAND_STOP',
    0x032: 'ACT_FREEFALL_LAND_STOP',
    0x033: 'ACT_SIDE_FLIP_LAND_STOP',
    0x034: 'ACT_HOLD_JUMP_LAND_STOP',
    0x035: 'ACT_HOLD_FREEFALL_LAND_STOP',
    0x036: 'ACT_AIR_THROW_LAND',
    0x038: 'ACT_TWIRL_LAND',
    0x039: 'ACT_LAVA_BOOST_LAND',
    0x03A: 'ACT_TRIPLE_JUMP_LAND_STOP',
    0x03B: 'ACT_BACKFLIP_LAND_STOP',
    0x03C: 'ACT_GROUND_POUND_LAND',
    0x040: 'ACT_WALKING',
    0x045: 'ACT_TURNING_AROUND',
    0x046: 'ACT_FINISH_TURNING_AROUND',
    0x047: 'ACT_BRAKING',
    0x04A: 'ACT_CRAWLING',
    0x04B: 'ACT_BURNING_GROUND',
    0x04C: 'ACT_DECELERATING',
    0x070: 'ACT_JUMP_LAND',
    0x071: 'ACT_FREEFALL_LAND',
    0x072: 'ACT_DOUBLE_JUMP_LAND',
    0x073: 'ACT_SIDE_FLIP_LAND',
    0x074: 'ACT_HOLD_JUMP_LAND',
    0x075: 'ACT_HOLD_FREEFALL_LAND',
    0x077: 'ACT_TRIPLE_JUMP_LAND',
    0x078: 'ACT_BACKFLIP_LAND',
}

_AIR_ACTIONS = {
    0x080: 'ACT_JUMP',
    0x081: 'ACT_DOUBLE_JUMP',
    0x082: 'ACT_TRIPLE_JUMP',
    0x083: 'ACT_BACKFLIP',
    0x087: 'ACT_SIDE_FLIP',
    0x088: 'ACT_LONG_JUMP',
    0x08C: 'ACT_FREEFALL',
    0x08D: 'ACT_FREEFALL_LAND',
}

ACT_FLAG_AIR = 0x00000800


def pub_names(reason: int) -> str:
    names = [name for bit, name in _PUB_BITS if reason & bit]
    extra = reason & ~sum(bit for bit, _ in _PUB_BITS)
    if extra:
        names.append(f'?0x{extra:X}')
    return '|'.join(names) if names else '(ninguna)'


def act_name(action: int) -> str:
    aid = action & 0x1FF
    if aid in _GROUND_ACTIONS:
        return _GROUND_ACTIONS[aid]
    if aid in _AIR_ACTIONS:
        return _AIR_ACTIONS[aid]
    return f'act_id=0x{aid:03X}'


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--binary', default='./build/us_pc/sm64.us')
    ap.add_argument('--shm-name', default='probe_fs')
    ap.add_argument('--level', default='9')
    ap.add_argument('--star', default='1')
    ap.add_argument('--speed', default='20')
    ap.add_argument('--max-hold', type=int, default=60)
    ap.add_argument('--ticks', type=int, default=40,
                    help='publicaciones a registrar tras cargar el nivel')
    ap.add_argument('--no-hold', action='store_true',
                    help='no pasar --hold-until-decidable (baseline)')
    args = ap.parse_args()

    extra = [
        '--level', str(args.level),
        '--star', str(args.star),
        '--no-music',
        '--speed', str(args.speed),
    ]
    if not args.no_hold:
        extra += ['--hold-until-decidable', '--max-hold', str(args.max_hold)]

    conn = SM64Connection(
        shm_name=args.shm_name,
        game_binary=args.binary,
        extra_args=extra,
        no_render=True,
        hold_until_decidable=not args.no_hold,
        max_hold=args.max_hold,
        speed=float(args.speed),
    )

    print(f'[probe] binario={args.binary} extra={" ".join(extra)}')
    print(f'[probe] timeout derivado = {conn.timeout:.3f}s')

    neutral = encode_action()
    jump = encode_action(jump=1)

    rows = []
    # El finally no es opcional: sin close() se queda vivo el proceso del juego
    # (y su shm y sus dos semaforos) en cuanto algo lance aqui dentro.
    try:
        conn.launch()
        s = conn.wait_for_level()
        print(f'[probe] nivel cargado en {conn.warmup_steps} frames '
              f'(frame={s["frame"]}, action=0x{s["action"]:08X})')
        print()
        print(f'{"tic":>4} {"frame":>7} {"dframe":>6} {"held":>4} {"in":>7} '
              f'{"action":>10} {"air":>3}  {"act_name":<26} publishReason')
        print('-' * 110)

        prev_frame = s['frame']
        for tic in range(args.ticks):
            # Alternar A / neutro: buttonPressed solo se activa en la
            # transicion, con A fijo Mario saltaria una sola vez.
            bits = jump if tic % 2 == 0 else neutral
            conn.send_action(bits)
            s = conn.wait_state()

            dframe = s['frame'] - prev_frame
            prev_frame = s['frame']
            rows.append({
                'tic': tic, 'frame': s['frame'], 'dframe': dframe,
                'held': s['framesHeld'], 'action': s['action'],
                'reason': s['publishReason'], 'inLevel': s['inLevel'],
            })
            print(f'{tic:>4} {s["frame"]:>7} {dframe:>6} {s["framesHeld"]:>4} '
                  f'{"IN" if s["inLevel"] else "out":>7} '
                  f'0x{s["action"]:08X} '
                  f'{"AIR" if s["action"] & ACT_FLAG_AIR else "-":>3}  '
                  f'{act_name(s["action"]):<26} {pub_names(s["publishReason"])}')
    finally:
        conn.close()

    # --- Resumen / criterios ------------------------------------------------
    print()
    print('=== RESUMEN ===')
    bad = [r for r in rows if r['dframe'] != r['held']]
    print(f'[1] publicaciones registradas: {len(rows)}')
    if rows:
        helds = [r['held'] for r in rows]
        print(f'    framesHeld: min={min(helds)} max={max(helds)} '
              f'media={sum(helds)/len(helds):.2f}')
        air = sum(1 for r in rows if r['action'] & ACT_FLAG_AIR)
        print(f'    publicaciones con ACT_FLAG_AIR: {air}/{len(rows)}')
    print(f'[2] INVARIANTE dframe == framesHeld: '
          f'{"OK" if not bad else f"ROTO en {len(bad)} tics"}')
    for r in bad:
        print(f'    tic {r["tic"]}: frame={r["frame"]} dframe={r["dframe"]} '
              f'framesHeld={r["held"]}')
    if rows:
        maxhold_hits = [r['held'] for r in rows if r['reason'] & PUB_MAXHOLD]
        print(f'[3] tics que salieron por MAXHOLD: {len(maxhold_hits)}'
              + (f'  framesHeld observados: {sorted(set(maxhold_hits))}'
                 if maxhold_hits else ''))
        print(f'    (con --max-hold {args.max_hold} el framesHeld de un MAXHOLD '
              f'debe ser exactamente {args.max_hold})')
    return 0 if not bad else 1


if __name__ == '__main__':
    sys.exit(main())
