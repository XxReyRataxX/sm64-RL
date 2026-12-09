#!/usr/bin/env python3
"""Sondeo del frame skip (--hold-until-decidable / --max-hold).

Lanza UNA instancia headless del juego en Bob-omb Battlefield, espera a que
cargue el nivel y alterna A_BUTTON / neutro imprimiendo un log por publicacion
con `frame`, `dframe`, `framesHeld`, `action` y `publishReason` descodificado.

Para que vale: comprobar los tres criterios del frame skip sin lanzar el
entrenamiento entero.

  1. Un salto produce UNA SOLA publicacion, con framesHeld en el rango 15-30, y
     la `action` devuelta es de suelo (no ACT_JUMP): el agente no vuelve a
     decidir hasta aterrizar. Desglose medido por tipo de salto:
         salto simple (ACT_JUMP)        -> framesHeld ~= 22
         doble salto  (ACT_DOUBLE_JUMP) -> framesHeld ~= 27  (sube mas alto)
     Los dos valores son CORRECTOS y reproducibles; el 27 no es una anomalia.
  2. INVARIANTE dframe == framesHeld en TODOS los tics. Si falla, hay frames
     avanzando sin contabilizarse (el bug que mataria cualquier recompensa
     normalizada por frame).
  3. Con --max-hold 1 el log es equivalente a no tener frame skip:
     framesHeld == 1 y una publicacion por frame.

OJO con el input: el juego calcula `buttonPressed = button & (button ^
buttonDown)`, asi que A solo cuenta en la TRANSICION de suelto a pulsado. Con A
mantenido fijo Mario salta una vez y luego nada mas, lo que haria parecer roto
el frame skip cuando lo roto seria el sondeo. De ahi que se alterne A / neutro.

Casos limite (paso 4). Se montan con --input y --extra-arg, sin presets magicos:

    # poste / ACT_GROUP_AUTOMATIC: cae encima de un arbol de BoB y lo agarra.
    # Mario agarrado NO sale solo del estado => tiene que salir por MAXHOLD.
    probe_frame_skip.py --render --input neutral --max-hold 30 --ticks 25 \
        --extra-arg --spawn-x --extra-arg -4268 \
        --extra-arg --spawn-y --extra-arg 1500 \
        --extra-arg --spawn-z --extra-arg 4768

    # --spawn-y sin suelo: Mario flota en ACT_IDLE (decidible => 1 frame/tic)
    probe_frame_skip.py --input neutral --extra-arg --spawn-x --extra-arg 20000 \
        --extra-arg --spawn-y --extra-arg 1000 --extra-arg --spawn-z --extra-arg 20000

    # muerte: monton de bob-ombs encima del spawn, Mario quieto
    probe_frame_skip.py --input neutral --ticks 400 \
        --extra-arg --enemy --extra-arg bobomb,0,-6558,auto,6464 ...

Uso:
    python3 .claude/scripts/probe_frame_skip.py [--max-hold 60] [--ticks 40]
                                                [--speed 20] [--star 1] [--render]
                                                [--input jump-alt|neutral|forward]
                                                [--extra-arg X ...]
"""

import argparse
import os
import sys

# El script vive en .claude/scripts/, el paquete gymnasium_env en la raiz.
sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..')))

from gymnasium_env.envs.sm64_actions import encode_action                 # noqa: E402
from gymnasium_env.envs.sm64_connection import SM64Connection, PUB_DEAD   # noqa: E402
from gymnasium_env.envs.sm64_connection import (                          # noqa: E402
    PUB_AIR_GAP, PUB_DECIDABLE, PUB_DISABLED, PUB_MAXHOLD, PUB_NOT_IN_LEVEL,
    PUB_STAR,
)

# Nombres de bits de publishReason, para que el log se lea.
_PUB_BITS = [
    (PUB_DECIDABLE,    'DECIDABLE'),
    (PUB_DEAD,         'DEAD'),
    (PUB_STAR,         'STAR'),
    (PUB_NOT_IN_LEVEL, 'NOT_IN_LEVEL'),
    (PUB_MAXHOLD,      'MAXHOLD'),
    (PUB_DISABLED,     'DISABLED'),
    (PUB_AIR_GAP,      'AIR_GAP'),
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

# Acciones de ACT_GROUP_AUTOMATIC (5 << 6): NO son decidibles y varias de ellas
# NO terminan solas (el poste es el caso critico: solo se sale con input).
_AUTO_ACTIONS = {
    0x140: 'ACT_HOLDING_POLE',
    0x141: 'ACT_GRAB_POLE_SLOW',
    0x142: 'ACT_GRAB_POLE_FAST',
    0x143: 'ACT_CLIMBING_POLE',
    0x144: 'ACT_TOP_OF_POLE_TRANSITION',
    0x145: 'ACT_TOP_OF_POLE',
    0x14B: 'ACT_LEDGE_GRAB',
    0x14C: 'ACT_LEDGE_CLIMB_SLOW_1',
    0x150: 'ACT_LEDGE_CLIMB_DOWN',
    0x151: 'ACT_LEDGE_CLIMB_FAST',
    0x152: 'ACT_GRABBED',
    0x153: 'ACT_IN_CANNON',
    0x154: 'ACT_TORNADO_TWIRLING',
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
    # Acciones que SOLO se pueden pedir en el aire: son la razon de existir del
    # hueco de decision aereo (--air-hold).
    0x08A: 'ACT_DIVE',
    0x0A9: 'ACT_GROUND_POUND',
    0x0AC: 'ACT_JUMP_KICK',
    0x056: 'ACT_DIVE_SLIDE',
}

ACT_DIVE = 0x0188088A

ACT_FLAG_AIR = 0x00000800
ACT_GROUP_MASK = 0x000001C0
ACT_GROUP_AUTOMATIC = 0x00000140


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
    if aid in _AUTO_ACTIONS:
        return _AUTO_ACTIONS[aid]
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
    ap.add_argument('--air-hold', type=int, default=None,
                    help='hueco de decision en el aire (frames). Si no se pasa, '
                         'el binario usa su default (4). 0 = desactivado')
    ap.add_argument('--ticks', type=int, default=40,
                    help='publicaciones a registrar tras cargar el nivel')
    ap.add_argument('--no-hold', action='store_true',
                    help='no pasar --hold-until-decidable (baseline)')
    ap.add_argument('--render', action='store_true',
                    help='abre la ventana del juego (por defecto headless)')
    ap.add_argument('--step-timeout', type=float, default=2.0,
                    help='suelo del timeout por publicacion. OJO con --render: '
                         'el timeout derivado usa los 30 fps NOMINALES, y un '
                         'render lento (WSLg) tarda mas que eso por frame')
    ap.add_argument('--input', default='jump-alt',
                    choices=['jump-alt', 'neutral', 'forward', 'dive',
                             'fwd-jump-alt', 'pole'],
                    help='patron de input: jump-alt alterna A/neutro (default), '
                         'neutral no pulsa nada, forward mantiene el stick arriba, '
                         'dive corre, salta y pulsa B en el primer tic AIR+AIR_GAP, '
                         'fwd-jump-alt corre hacia delante y alterna A/neutro '
                         '(para meterse en un arbol/poste o en una cornisa), '
                         'pole = fwd-jump-alt hasta agarrar un estado del grupo '
                         'AUTOMATIC y luego neutro para siempre (test de la '
                         'salida de emergencia por MAXHOLD)')
    ap.add_argument('--run-tics', type=int, default=40,
                    help='patron dive: tics de carrerilla antes de saltar. El '
                         'dive exige forwardVel > 28 (si no sale ACT_JUMP_KICK)')
    ap.add_argument('--extra-arg', action='append', default=[], dest='extra_arg',
                    help='argumento crudo extra para el binario (repetible); '
                         'para --spawn-*, --enemy, etc.')
    ap.add_argument('--expect-y', type=float, default=None,
                    help='GUARDA DE CORDURA: altura del suelo esperada en el '
                         'spawn. Si |posY - expect| > --expect-y-tol el sondeo '
                         'se ABORTA en vez de medir sobre un spawn roto')
    ap.add_argument('--expect-y-tol', type=float, default=50.0)
    ap.add_argument('--show-xz', action='store_true',
                    help='anade columnas posX/posZ al log (para comprobar hacia '
                         'donde se mueve Mario: el stick es RELATIVO A LA CAMARA, '
                         'no al yaw de Mario)')
    ap.add_argument('--stop-on', default='',
                    help='corta el bucle en el primer tic cuyo publishReason '
                         'contenga este bit: DEAD|STAR|NOT_IN_LEVEL')
    args = ap.parse_args()

    extra = [
        '--level', str(args.level),
        '--star', str(args.star),
        '--no-music',
        '--speed', str(args.speed),
    ]
    if not args.no_hold:
        extra += ['--hold-until-decidable', '--max-hold', str(args.max_hold)]
        if args.air_hold is not None:
            extra += ['--air-hold', str(args.air_hold)]
    extra += args.extra_arg

    conn = SM64Connection(
        shm_name=args.shm_name,
        game_binary=args.binary,
        extra_args=extra,
        no_render=not args.render,
        hold_until_decidable=not args.no_hold,
        max_hold=args.max_hold,
        speed=float(args.speed),
        timeout=args.step_timeout,
    )

    print(f'[probe] binario={args.binary} extra={" ".join(extra)}')
    print(f'[probe] timeout derivado = {conn.timeout:.3f}s')

    neutral = encode_action()
    jump = encode_action(jump=1)
    forward = encode_action(stick=1)
    attack = encode_action(attack=1)
    # El dive exige forwardVel > 28.0f (mario_actions_airborne.c:110); con menos
    # el juego da ACT_JUMP_KICK. Por eso el patron 'dive' mantiene el stick
    # adelante en TODOS los tics y hace carrerilla antes de saltar.
    fwd_jump = encode_action(stick=1, jump=1)
    fwd_attack = encode_action(stick=1, attack=1)

    # Estado del patron 'dive'. El juego calcula
    #   buttonPressed = button & (button ^ buttonDown)
    # asi que B solo cuenta en la TRANSICION suelto->pulsado: por eso el tic
    # anterior al de la B tiene que ir SIN B (aqui va neutro o solo A). Si no,
    # el dive no saldria y parecerian fallar el diseno y no el sondeo.
    grabbed = False
    dive = {'jumped': False, 'b_tic': None, 'b_state': None, 'seen': None,
            'air_gap_tic': None, 'jump_vel': None}

    stop_bit = {'DEAD': PUB_DEAD, 'STAR': PUB_STAR,
                'NOT_IN_LEVEL': PUB_NOT_IN_LEVEL}.get(args.stop_on.upper(), 0)

    rows = []
    # El finally no es opcional: sin close() se queda vivo el proceso del juego
    # (y su shm y sus dos semaforos) en cuanto algo lance aqui dentro.
    try:
        conn.launch()
        s = conn.wait_for_level()
        print(f'[probe] nivel cargado en {conn.warmup_steps} frames '
              f'(frame={s["frame"]}, action=0x{s["action"]:08X})')

        # --- GUARDA DE CORDURA DEL SPAWN ----------------------------------
        # Los sondeos de la primera tanda midieron sobre spawns rotos (X/Z
        # fuera de la malla de BoB y --spawn-y explicita => find_floor NULL =>
        # Mario flotando o cayendose al fallback del warp). Esto lo hace
        # imposible: se imprime SIEMPRE el estado inicial y se ABORTA si no es
        # un estado de suelo dentro del nivel.
        # REGLA: nunca pasar --spawn-y; omitirla deja el auto-floor de
        # find_floor(), que es el unico camino seguro.
        print(f'[probe] spawn: pos=({s["pos0"]:.1f}, {s["pos1"]:.1f}, '
              f'{s["pos2"]:.1f}) yaw={s["faceAngle1"]} '
              f'action=0x{s["action"]:08X} ({act_name(s["action"])}) '
              f'inLevel={s["inLevel"]} fVel={s["forwardVel"]:.2f} '
              f'health=0x{s["health"]:04X}')
        guard = []
        if not s['inLevel']:
            guard.append('inLevel == 0')
        if s['action'] & ACT_FLAG_AIR:
            guard.append(f'la accion inicial es AEREA (0x{s["action"]:08X})')
        if (s['action'] & 0x1FF) == 0x08C:
            guard.append('la accion inicial es ACT_FREEFALL (Mario cayendo)')
        if args.expect_y is not None and abs(s['pos1'] - args.expect_y) > args.expect_y_tol:
            guard.append(f'posY {s["pos1"]:.1f} != {args.expect_y:.1f} '
                         f'+-{args.expect_y_tol:.0f} (spawn fuera del suelo)')
        if guard:
            print('[probe] TEST INVALIDO, guarda de cordura del spawn: '
                  + '; '.join(guard))
            return 3
        print()
        print(f'{"tic":>4} {"frame":>7} {"dframe":>6} {"held":>4} {"in":>7} '
              f'{"hp":>5} {"hpMin":>5} {"posY":>9} '
              f'{"action":>10} {"air":>3} {"fVel":>6} '
              f'{"posX/posZ" if args.show_xz else "":>17}  {"act_name":<24} publishReason')
        print('-' * 140)

        prev_frame = s['frame']
        for tic in range(args.ticks):
            # jump-alt ALTERNA A / neutro: buttonPressed solo se activa en la
            # transicion, con A fijo Mario saltaria una sola vez.
            if args.input == 'neutral':
                bits = neutral
            elif args.input == 'forward':
                bits = forward
            elif args.input == 'dive':
                in_air = bool(s['action'] & ACT_FLAG_AIR)
                air_gap = bool(s['publishReason'] & PUB_AIR_GAP)
                if in_air and air_gap and dive['air_gap_tic'] is None:
                    dive['air_gap_tic'] = tic
                if tic < args.run_tics:
                    bits = forward                   # carrerilla
                elif not dive['jumped']:
                    bits = fwd_jump                  # A desde suelto
                    dive['jumped'] = True
                    dive['jump_vel'] = s['forwardVel']
                elif (dive['b_tic'] is None and in_air and air_gap):
                    bits = fwd_attack                # B desde suelto
                    dive['b_tic'] = tic
                    dive['b_state'] = dict(s)
                else:
                    bits = forward                   # A y B sueltos
            elif args.input == 'fwd-jump-alt':
                bits = fwd_jump if tic % 2 == 0 else forward
            elif args.input == 'pole':
                # Una vez agarrado el poste/arbol se suelta TODO el input: el
                # estado del grupo AUTOMATIC no termina solo, asi que la unica
                # salida posible es RL_PUB_MAXHOLD.
                if (s['action'] & ACT_GROUP_MASK) == ACT_GROUP_AUTOMATIC:
                    grabbed = True
                bits = neutral if grabbed else (fwd_jump if tic % 2 == 0 else forward)
            else:
                bits = jump if tic % 2 == 0 else neutral
            conn.send_action(bits)
            s = conn.wait_state()

            dframe = s['frame'] - prev_frame
            prev_frame = s['frame']
            rows.append({
                'tic': tic, 'frame': s['frame'], 'dframe': dframe,
                'held': s['framesHeld'], 'action': s['action'],
                'reason': s['publishReason'], 'inLevel': s['inLevel'],
                'health': s['health'], 'healthMin': s['healthMin'],
                'posY': s['pos1'], 'isDead': s['isDead'],
            })
            print(f'{tic:>4} {s["frame"]:>7} {dframe:>6} {s["framesHeld"]:>4} '
                  f'{"IN" if s["inLevel"] else "out":>7} '
                  f'0x{s["health"]:04X} 0x{s["healthMin"]:04X} '
                  f'{s["pos1"]:>9.1f} '
                  f'0x{s["action"]:08X} '
                  f'{"AIR" if s["action"] & ACT_FLAG_AIR else "-":>3} '
                  f'{s["forwardVel"]:>6.1f} '
                  + (f'{s["pos0"]:>8.0f}/{s["pos2"]:<8.0f} ' if args.show_xz else '')
                  + f' {act_name(s["action"]):<24} {pub_names(s["publishReason"])}')

            if args.input == 'dive' and dive['b_tic'] is not None \
                    and dive['seen'] is None and s['action'] == ACT_DIVE:
                dive['seen'] = dict(s)
                dive['seen']['tic'] = tic

            if stop_bit and (s['publishReason'] & stop_bit):
                print(f'[probe] corte: publishReason trae {args.stop_on.upper()} '
                      f'en el tic {tic}')
                break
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
        gap = sum(1 for r in rows if r['reason'] & PUB_AIR_GAP)
        print(f'    publicaciones con AIR_GAP: {gap}/{len(rows)}')
    print(f'[2] INVARIANTE dframe == framesHeld: '
          f'{"OK" if not bad else f"ROTO en {len(bad)} tics"}')
    for r in bad:
        print(f'    tic {r["tic"]}: frame={r["frame"]} dframe={r["dframe"]} '
              f'framesHeld={r["held"]}')
    if rows:
        maxhold_hits = [r['held'] for r in rows if r['reason'] & PUB_MAXHOLD]
        for bit, name in ((PUB_DEAD, 'DEAD'), (PUB_STAR, 'STAR'),
                          (PUB_NOT_IN_LEVEL, 'NOT_IN_LEVEL')):
            hits = [r for r in rows if r['reason'] & bit]
            if hits:
                r = hits[0]
                print(f'    primer {name}: tic {r["tic"]} frame={r["frame"]} '
                      f'framesHeld={r["held"]} health=0x{r["health"]:04X} '
                      f'healthMin=0x{r["healthMin"]:04X} '
                      f'action=0x{r["action"]:08X} ({len(hits)} tics en total)')
        print(f'[3] tics que salieron por MAXHOLD: {len(maxhold_hits)}'
              + (f'  framesHeld observados: {sorted(set(maxhold_hits))}'
                 if maxhold_hits else ''))
        print(f'    (con --max-hold {args.max_hold} el framesHeld de un MAXHOLD '
              f'debe ser exactamente {args.max_hold})')
    if args.input == 'dive':
        print()
        print('=== DIVE (hueco de decision aereo) ===')
        if dive['jump_vel'] is not None:
            print(f'    forwardVel al pulsar A: {dive["jump_vel"]:.2f} '
                  f'(el dive exige > 28.0)')
        if dive['air_gap_tic'] is None:
            print('    NO hubo ningun tic con ACT_FLAG_AIR + AIR_GAP')
        else:
            print(f'    primer tic AIR+AIR_GAP: {dive["air_gap_tic"]}')
        if dive['b_tic'] is None:
            print('    B nunca se pudo mandar (no hubo tic aereo)')
        else:
            b = dive['b_state']
            print(f'    B mandada en el tic {dive["b_tic"]} '
                  f'(frame={b["frame"]} action=0x{b["action"]:08X} '
                  f'{act_name(b["action"])} held={b["framesHeld"]})')
        if dive['seen'] is None:
            print(f'    ACT_DIVE (0x{ACT_DIVE:08X}): NO alcanzado')
        else:
            d = dive['seen']
            print(f'    ACT_DIVE alcanzado en el tic {d["tic"]}: '
                  f'action=0x{d["action"]:08X} frame={d["frame"]} '
                  f'held={d["framesHeld"]} reason={pub_names(d["publishReason"])}')
        if dive['seen'] is None:
            return 2

    return 0 if not bad else 1


if __name__ == '__main__':
    sys.exit(main())
