"""
Conexión Python ↔ SM64 via POSIX shared memory + semáforos.

Protocolo (modo --state-sync):
  Juego publica estado → sem_post(state) → Python lee → escribe actionBits
  → sem_post(action) → Juego avanza un frame → repite.

Dependencia: pip install posix-ipc
"""
import mmap
import struct
import subprocess
import time

import numpy as np
import posix_ipc

# ---------------------------------------------------------------------------
# Layout del struct RLStateShm  (src/pc/rl_state.h)
#
# uint32 magic, version, frame
# float  pos[3], vel[3], forwardVel
# int32  faceAngle[3]
# uint32 action, prevAction, actionState, actionTimer
# int32  numCoins, health, floorAngle
# uint32 flags, input
# uint8  isDead, starCollected, inLevel, inAir
# uint32 polarGrid[8][3][4]         <- rejilla polar de enemigos (96 celdas)
# float  distToNearestEnemy          <- distancia XZ al enemigo mas cercano
# uint32 numEnemiesInRadius          <- cuantos enemigos caen dentro del radio
# uint32 framesHeld, publishReason   <- metadatos del frame skip (hold)
# int32  healthMin
# uint32 actionBits                  <- unico campo que escribe Python, ultimo
#
# La rejilla polar sustituye al array RLEnemy[16] anterior (version 4). Es un
# tensor de forma (sectores=8, anillos=3, tipos=4) con CONTEO entero de
# enemigos por celda:
#   - sector: 45 grados cada uno, ROTADO por faceAngle[1] de Mario, de forma
#     que sector 0 = delante de Mario.
#   - anillo: [0, 500) / [500, 1000) / [1000, 2000) unidades SM64 en XZ.
#   - tipo:   0=Goomba, 1=Bobomb(negro), 2=ChainChomp, 3=KingBobomb.
# Los Bob-omb rosa (NPC amistoso) y cualquier otro behavior quedan fuera.
# distToNearestEnemy vale RL_POLAR_RADIUS_MAX (2000.0) cuando no hay ninguno
# dentro del radio; numEnemiesInRadius es el conteo total dentro del radio.
#
# framesHeld / publishReason / healthMin describen cuanto avanzo el juego
# desde la publicacion anterior y por que se publico este frame.
# framesHeld >= 1 SIEMPRE (invariante del ABI). Con el frame skip apagado el
# juego publica cada frame: framesHeld == 1 y publishReason == PUB_DISABLED.
# publishReason es un bitmask (PUB_*), no un enum: pueden darse varias razones.
#
# No hay seqlock: la sincronizacion la dan los semaforos POSIX (--state-sync),
# que garantizan que el struct ya esta escrito por completo cuando Python lee.
#
# REGLA DURA: este formato es un ABI compartido con src/pc/rl_state.h. Cualquier
# cambio de campos obliga a bumpear RL_STATE_VERSION / SHM_VERSION y a tocar
# ambos lados EN EL MISMO COMMIT.
# ---------------------------------------------------------------------------

# Dimensiones de la rejilla polar (deben coincidir con src/pc/rl_polar_grid.h).
RL_POLAR_SECTORS = 8
RL_POLAR_RINGS   = 3
RL_POLAR_TYPES   = 4
RL_POLAR_CELLS   = RL_POLAR_SECTORS * RL_POLAR_RINGS * RL_POLAR_TYPES   # 96
RL_POLAR_RADIUS_MAX = 2000.0

# Tipos de enemigo en la rejilla (RLEnemyType en src/pc/rl_polar_grid.h).
ENEMY_TYPE_GOOMBA      = 0
ENEMY_TYPE_BOBOMB      = 1
ENEMY_TYPE_CHAIN_CHOMP = 2
ENEMY_TYPE_KING_BOBOMB = 3

# Bitmask de publishReason (RL_PUB_* en src/pc/rl_state.h)
PUB_DECIDABLE    = 1 << 0   # Mario esta en un estado en que decidir importa
PUB_DEAD         = 1 << 1   # isDead paso a 1 durante el hold
PUB_STAR         = 1 << 2   # starCollected paso a 1 durante el hold
PUB_NOT_IN_LEVEL = 1 << 3   # inLevel paso a 0 (carga / salida de area)
PUB_MAXHOLD      = 1 << 4   # se agoto el limite de frames del hold
PUB_DISABLED     = 1 << 5   # frame skip apagado: se publica cada frame
PUB_AIR_GAP      = 1 << 6   # hueco de decision en el aire (--air-hold N)

_HEAD_FMT = '<IIIfffffffiiiIIIIiiiIIBBBB'   # hasta inAir incluido
SHM_FMT   = _HEAD_FMT + f'{RL_POLAR_CELLS}I' + 'fI' + 'IIi' + 'I'
SHM_SIZE  = struct.calcsize(SHM_FMT)
SHM_MAGIC = 0x534D3634  # 'SM64'
SHM_VERSION = 5         # RL_STATE_VERSION en src/pc/rl_state.h (bump desde 4)


def _polar_cell_name(s: int, r: int, t: int) -> str:
    return f'polar_s{s}_r{r}_t{t}'


_FIELDS = [
    'magic', 'version', 'frame',
    'pos0', 'pos1', 'pos2',
    'vel0', 'vel1', 'vel2',
    'forwardVel',
    'faceAngle0', 'faceAngle1', 'faceAngle2',
    'action', 'prevAction', 'actionState', 'actionTimer',
    'numCoins', 'health', 'floorAngle',
    'flags', 'input',
    'isDead', 'starCollected', 'inLevel', 'inAir',
] + [
    _polar_cell_name(s, r, t)
    for s in range(RL_POLAR_SECTORS)
    for r in range(RL_POLAR_RINGS)
    for t in range(RL_POLAR_TYPES)
] + [
    'distToNearestEnemy', 'numEnemiesInRadius',
    'framesHeld', 'publishReason', 'healthMin',
    'actionBits',
]
_IDX = {name: i for i, name in enumerate(_FIELDS)}

# Offset en bytes de actionBits dentro del struct. actionBits es el ultimo campo
# del struct C por contrato (ver rl_state.h), de ahi el -4.
ACTIONBITS_OFFSET = SHM_SIZE - 4

# Sanity check del ABI: si esto salta, el struct C y SHM_FMT se han desincronizado.
# HEAD = 92 bytes, polar = 96*4 = 384, dist+num = 4+4, tail = 4+4+4+4 = 16
# Total esperado: 92 + 384 + 8 + 16 = 500 bytes.
assert SHM_SIZE == 500, f'RLStateShm deberia medir 500 bytes, mide {SHM_SIZE}'
assert len(_FIELDS) == len(struct.unpack(SHM_FMT, b'\0' * SHM_SIZE)), \
    '_FIELDS no cuadra con SHM_FMT'


def polar_grid(state: dict) -> np.ndarray:
    """Devuelve la rejilla polar como np.ndarray shape (8, 3, 4) dtype uint32.

    Convencion: sector 0 = delante de Mario (rotada por faceAngle[1]);
    anillo 0 = [0, 500) unidades, anillo 2 = [1000, 2000) unidades;
    tipo segun ENEMY_TYPE_* de este modulo.
    """
    out = np.empty((RL_POLAR_SECTORS, RL_POLAR_RINGS, RL_POLAR_TYPES),
                   dtype=np.uint32)
    for s in range(RL_POLAR_SECTORS):
        for r in range(RL_POLAR_RINGS):
            for t in range(RL_POLAR_TYPES):
                out[s, r, t] = state[_polar_cell_name(s, r, t)]
    return out


def read_state(buf) -> dict:
    """Lee el estado del juego desde la shm.

    Lectura directa: el semaforo `state` solo se postea despues de que C haya
    terminado de escribir el struct, asi que nunca se observa a medio escribir.
    """
    vals = struct.unpack_from(SHM_FMT, bytes(buf[:SHM_SIZE]))
    return {name: vals[i] for i, name in enumerate(_FIELDS)}


def write_action(buf, action_bits: int):
    """Escribe actionBits en el bloque compartido."""
    struct.pack_into('<I', buf, ACTIONBITS_OFFSET, action_bits & 0xFFFFFFFF)


class SM64Connection:
    """Gestiona el ciclo de vida del proceso del juego y la shm."""

    def __init__(self, shm_name: str, game_binary: str,
                 extra_args: list = None, timeout: float = 2.0,
                 startup_timeout: float = 15.0, no_render: bool = True,
                 hold_until_decidable: bool = False, max_hold: int = 12,
                 air_hold: int = 4, speed: float = 1.0):
        self.shm_name        = shm_name
        self.game_binary     = game_binary
        self.extra_args      = extra_args or []
        self.startup_timeout = startup_timeout
        self.no_render       = no_render
        self.hold_until_decidable = hold_until_decidable
        self.max_hold        = max_hold
        # Hueco de decision en el aire: cada cuantos frames de vuelo se publica.
        # 0 = desactivado (aguantar hasta aterrizar). Sin esto el agente nunca
        # recibe un tic con ACT_FLAG_AIR y no puede hacer dive / ground pound /
        # patada aerea. Solo tiene efecto con hold_until_decidable.
        self.air_hold        = air_hold

        # TIMEOUT DERIVADO DEL FRAME SKIP. Con --hold-until-decidable el juego
        # puede avanzar hasta `max_hold` frames antes de publicar, asi que el
        # tiempo entre dos estados ya no es "un frame": es hasta max_hold frames.
        # A 30 fps nominales ese peor caso dura max_hold/(30*speed) segundos; se
        # le da un margen x3 y un suelo de 2.0 s (el default historico), para no
        # dar por colgado un juego que simplemente esta aguantando la accion.
        # `speed` NO se reenvia al binario desde aqui (viene en extra_args): solo
        # se usa para este calculo.
        self.timeout = timeout
        if hold_until_decidable:
            worst_case = 3.0 * max(1, max_hold) / (30.0 * max(0.1, speed))
            self.timeout = max(timeout, 2.0, worst_case)

        # Nombres de los objetos POSIX (deben coincidir con los prefijos de
        # src/pc/rl_state.h: RL_SHM_PREFIX / RL_*_SEM_PREFIX).
        self._shm_path        = f'/sm64_state_{shm_name}'
        self._state_sem_path  = f'/sm64_state_{shm_name}'
        self._action_sem_path = f'/sm64_action_{shm_name}'

        self._proc      = None
        self._shm_obj   = None
        self._buf       = None
        self._state_sem = None
        self._action_sem = None

        # El handshake es estrictamente alterno: tras cada wait_state() el juego
        # se queda bloqueado en sem_wait(action) y NO publicara otro estado hasta
        # que le mandemos una accion. Si alguien llama a wait_state() dos veces
        # seguidas (p.ej. un reset() despues de un step() terminal), las dos
        # partes se esperan mutuamente y la unica salida es el timeout.
        # Este flag deja ver si "debemos" una accion. Ver resync().
        self._owes_action = False

        # Frames que costo el ultimo wait_for_level().
        self.warmup_steps = 0

    # ------------------------------------------------------------------

    def launch(self):
        """Lanza el juego y espera a que la shm esté publicada.

        El juego crea la shm con `shm_open`, que la deja a tamaño 0 antes del
        `ftruncate` y del `memset`, y solo despues crea los semaforos. Por eso
        NO basta con esperar a que el fichero exista: C escribe `magic` como
        ULTIMA operacion de su init (ver el contrato en src/pc/rl_state.c), asi
        que `magic == SHM_MAGIC` es la unica senal fiable de "todo listo":
        tamanio final + struct inicializado + semaforos creados.
        """
        args = [
            self.game_binary,
            '--state-shm', self.shm_name,
            '--state-sync',
        ]
        if self.no_render:
            args.append('--no-render')
        if self.hold_until_decidable:
            # El C ignora el hold si no hay --state-sync (lo avisa por stderr);
            # aqui siempre lo hay, asi que el flag tiene efecto.
            args += ['--hold-until-decidable', '--max-hold', str(self.max_hold)]
            args += ['--air-hold', str(self.air_hold)]
        args += self.extra_args

        self._owes_action = False
        self._proc = subprocess.Popen(args)

        try:
            head = self._wait_for_shm()
        except Exception:
            self.close()
            raise

        if head['version'] != SHM_VERSION:
            self.close()
            raise RuntimeError(
                f"ABI de shm incompatible: version={head['version']} "
                f"(esperado {SHM_VERSION}). Recompila el juego con "
                "`make version=us`."
            )

        # Garantizado por el contrato de `magic`: si la shm esta publicada, los
        # semaforos ya existen, asi que estas dos aperturas no pueden competir
        # con la creacion en C.
        self._state_sem  = posix_ipc.Semaphore(self._state_sem_path)
        self._action_sem = posix_ipc.Semaphore(self._action_sem_path)

    def _wait_for_shm(self) -> dict:
        """Hace polling hasta que la shm esta publicada (`magic` escrito).

        Reintenta el ciclo completo abrir + mapear + leer `magic`, porque cada
        paso puede caer en una ventana distinta del init de C:
          - antes del ftruncate : la shm mide 0 bytes y el mmap falla
          - antes del memset    : el mapeo funciona pero magic todavia vale 0
        """
        deadline = time.monotonic() + self.startup_timeout
        while time.monotonic() < deadline:
            if self._proc.poll() is not None:
                raise RuntimeError(
                    f"El juego murio durante el arranque "
                    f"(codigo {self._proc.returncode}) sin publicar "
                    f"{self._shm_path}"
                )

            try:
                shm_obj = posix_ipc.SharedMemory(self._shm_path)
            except posix_ipc.ExistentialError:
                time.sleep(0.02)   # C aun no ha llegado al shm_open
                continue

            try:
                buf = mmap.mmap(shm_obj.fd, SHM_SIZE)
            except ValueError:
                # La shm existe pero C aun no ha hecho ftruncate: mide 0 bytes.
                time.sleep(0.02)
                continue
            finally:
                shm_obj.close_fd()

            head = read_state(buf)
            if head['magic'] != SHM_MAGIC:
                # Mapeada pero sin publicar todavia (magic sigue a 0).
                buf.close()
                time.sleep(0.02)
                continue

            self._shm_obj = shm_obj
            self._buf     = buf
            return head

        raise RuntimeError(
            f"Timeout de {self.startup_timeout}s esperando a que el juego "
            f"publique {self._shm_path}"
        )

    def close(self):
        """Cierra la conexión, termina el proceso y limpia los objetos POSIX."""
        self._owes_action = False

        if self._buf is not None:
            self._buf.close()
            self._buf = None
        self._shm_obj = None

        for sem in (self._state_sem, self._action_sem):
            if sem is not None:
                try:
                    sem.close()
                except posix_ipc.Error:
                    pass
        self._state_sem  = None
        self._action_sem = None

        if self._proc is not None:
            if self._proc.poll() is None:
                # El juego instala un handler de SIGTERM que limpia la shm y
                # los semaforos; le damos margen para que corra.
                self._proc.terminate()
                try:
                    self._proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    self._proc.kill()
                    self._proc.wait(timeout=3)
            self._proc = None

        # Cinturon y tirantes: si el juego murio por SIGKILL no corrio ningun
        # handler, y un semaforo huerfano conserva su contador. `sem_open` con
        # O_CREAT ignora el valor inicial si el objeto ya existe, asi que el
        # run siguiente heredaria ese contador y el handshake se
        # desincronizaria en silencio. Mejor desvincular aqui tambien.
        self._unlink_ipc()

    def _unlink_ipc(self):
        """Desvincula shm y semaforos. Idempotente: si ya no estan, no pasa nada."""
        try:
            posix_ipc.unlink_shared_memory(self._shm_path)
        except posix_ipc.ExistentialError:
            pass
        for path in (self._state_sem_path, self._action_sem_path):
            try:
                posix_ipc.unlink_semaphore(path)
            except posix_ipc.ExistentialError:
                pass

    def is_alive(self) -> bool:
        return self._proc is not None and self._proc.poll() is None

    # ------------------------------------------------------------------

    def wait_state(self) -> dict:
        """Bloquea hasta recibir nuevo estado del juego.

        Lanza RuntimeError si el juego murio: su shutdown pone `magic` a 0 antes
        del munmap, y nuestro mapeo sobrevive al shm_unlink, asi que sin ese
        check leeriamos datos rancios indefinidamente.
        """
        if self._buf is None:
            raise RuntimeError("La conexion no esta abierta: falta launch().")

        try:
            self._state_sem.acquire(timeout=self.timeout)
        except posix_ipc.BusyError:
            # Distinguimos los dos motivos reales del timeout, porque el
            # mensaje de posix_ipc ("Semaphore is busy") no dice nada util.
            if not self.is_alive():
                raise RuntimeError(
                    "El juego murio sin publicar estado "
                    f"(codigo {self._proc.returncode if self._proc else '?'})."
                ) from None
            hold_hint = (
                f" Frame skip ACTIVO (max_hold={self.max_hold}): el juego puede "
                f"avanzar hasta {self.max_hold} frames antes de publicar, asi que "
                "un timeout corto puede ser falso positivo — el timeout ya se "
                "deriva de max_hold y speed, revisa que `speed` sea el real."
                if self.hold_until_decidable else
                " El frame skip esta apagado: se espera un estado por frame."
            )
            raise RuntimeError(
                f"Timeout de {self.timeout:.3f}s esperando estado del juego. "
                "Si el juego sigue vivo, el handshake esta desincronizado: "
                "¿dos wait_state() seguidos sin send_action() en medio?"
                + hold_hint
            ) from None

        s = read_state(self._buf)
        if s['magic'] != SHM_MAGIC:
            raise RuntimeError(
                "El juego cerro la shm (magic=0): el proceso ha terminado."
            )
        self._owes_action = True
        return s

    def send_action(self, action_bits: int):
        """Envía una acción al juego y lo desbloquea."""
        if self._buf is None:
            raise RuntimeError("La conexion no esta abierta: falta launch().")
        write_action(self._buf, action_bits)
        self._action_sem.release()
        self._owes_action = False

    @property
    def owes_action(self) -> bool:
        """True si el juego esta bloqueado esperando nuestra accion."""
        return self._owes_action

    def resync(self, neutral_bits: int = 0) -> dict:
        """Devuelve un estado fresco dejando el handshake en un punto limpio.

        Pensado para reset(): tras un step() terminal el juego esta parado en
        sem_wait(action), asi que primero hay que pagar esa accion (un frame con
        input neutro) y solo despues esperar el estado siguiente. Llamar
        directamente a wait_state() ahi es un deadlock garantizado.
        """
        if self._owes_action:
            self.send_action(neutral_bits)
        return self.wait_state()

    def wait_for_level(self, max_steps: int = 1800,
                       neutral_bits: int = 0) -> dict:
        """Avanza frames con input neutro hasta que el nivel esta cargado.

        Medido en Bob-omb Battlefield: el juego tarda ~169 frames en cargar
        (logo + carga del nivel), y durante todos ellos Mario todavia no existe:
        `health = 0x0000`, `pos = (0,0,0)`, `action = 0`. Observaciones sin
        sentido para cualquier agente.

        Vive en la capa de conexion, y no en un entorno concreto, para que
        ningun env futuro tenga que repetirlo.

        Nota historica: C publicaba `isDead = (health < 0x100) || ...` sin
        consultar `inLevel`, asi que valia 1 durante todo el arranque y un
        entorno que empezase el episodio ahi lo terminaba en el primer step sin
        que nada pareciese roto. Eso ya esta arreglado en src/pc/rl_state.c: las
        cuatro banderas derivadas van guardadas por `inLevel`. Este metodo NO es
        redundante con ese arreglo — resuelve el otro problema, el de que las
        observaciones durante la carga no significan nada.

        Devuelve el primer estado ya dentro del nivel. `warmup_steps` queda con
        los frames que costo.
        """
        s = self.resync(neutral_bits)   # deja el handshake en un punto limpio
        self.warmup_steps = 0
        while not s['inLevel']:
            if self.warmup_steps >= max_steps:
                raise RuntimeError(
                    f"El nivel no cargo en {max_steps} frames: inLevel sigue "
                    f"a 0 (health=0x{s['health']:04x}, frame={s['frame']}). "
                    "¿Se le paso un --level valido al binario?"
                )
            self.send_action(neutral_bits)
            s = self.wait_state()
            self.warmup_steps += 1
        return s
