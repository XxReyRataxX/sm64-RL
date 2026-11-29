import java.util.ArrayList;
import java.util.List;

/**
 * Datos estáticos de Bob-omb Battlefield para la vista top-down del launcher.
 *
 * <p>Todo lo de aquí está copiado literalmente de los fuentes del juego, así que si
 * alguien mueve un objeto en el nivel esto se queda obsoleto en silencio:
 * <ul>
 *   <li>{@code levels/bob/areas/1/macro.inc.c} → objetos macro (goombas, bob-ombs,
 *       chain chomp, spawners…).</li>
 *   <li>{@code levels/bob/script.c} → objetos con acto (king bob-omb, koopas,
 *       bowling balls) y el {@code MARIO_POS} del warp por defecto.</li>
 * </ul>
 *
 * <p>Deliberadamente SIN dependencias de JavaFX: son datos puros, los colores van
 * como hex y los convierte quien dibuja. Así esta clase se puede compilar y testear
 * sin el SDK de JavaFX delante.
 */
public final class BobMap {

    private BobMap() {}

    // ── Encuadre del plano ─────────────────────────────────────
    /**
     * Bounding box usado para el plano. Los objetos reales de BoB llegan a ~7157 en X
     * y ~-7161 en Z, así que ±8000 los mete todos con un pequeño margen y además es un
     * número redondo: la rejilla de 1000 cae clavada en los bordes.
     */
    public static final double WORLD_MIN  = -8000.0;
    public static final double WORLD_MAX  =  8000.0;
    public static final double GRID_STEP  =  1000.0;

    /** Warp por defecto: {@code MARIO_POS(area 1, yaw 135, pos -6558, 0, 6464)}. */
    public static final double WARP_X   = -6558.0;
    public static final double WARP_Z   =  6464.0;
    public static final double WARP_YAW =    135.0;

    // ── Tipos de marcador ──────────────────────────────────────
    /** label = texto de leyenda, hex = color, r = radio en píxeles de canvas. */
    public enum Kind {
        GOOMBA         ("goomba",          "#8B5A2B", 4.0),
        GOOMBA_TRIPLET ("goomba x3",       "#C08A45", 6.5),
        CHAIN_CHOMP    ("chain chomp",     "#101010", 7.5),
        GATE           ("puerta chomp",    "#8A6A3A", 4.0),
        BOBOMB         ("bob-omb",         "#C0392B", 4.0),
        BOBOMB_STILL   ("bob-omb quieto",  "#7E2A20", 4.0),
        KING_BOBOMB    ("king bob-omb",    "#FF3B30", 9.5),
        KOOPA_QUICK    ("koopa the quick", "#4A90E2", 7.0),
        KOOPA          ("koopa troopa",    "#49B265", 6.0),
        WATER_BOMB     ("water bomb spw.", "#9B59B6", 5.0),
        BOWLING_BALL   ("bola de bolos",   "#9AA0A6", 5.0),
        BUDDY          ("bob-omb buddy",   "#FF8FB1", 4.0);

        public final String label;
        public final String hex;
        public final double r;

        Kind(String label, String hex, double r) {
            this.label = label; this.hex = hex; this.r = r;
        }
    }

    // ── Tipos CLI de --enemy (enum EnemyKind en src/pc/enemy_override.h) ──
    /**
     * Nombres aceptados por {@code --enemy TYPE,IDX,X,Y,Z}. Deben coincidir
     * literalmente con {@code sEnemyKindNames} de {@code src/pc/enemy_override.c}
     * y con {@code _ENEMY_TYPES} de {@code gymnasium_env/runner.py}.
     */
    public static final String OV_GOOMBA       = "goomba";
    public static final String OV_SPAWNER      = "spawner";
    public static final String OV_BOBOMB       = "bobomb";
    public static final String OV_BOBOMB_STILL = "bobomb_still";
    public static final String OV_KOOPA        = "koopa";

    /**
     * tag = texto corto dibujado encima del marcador (p.ej. "3"); puede ser null.
     *
     * <p>{@code ovType} / {@code ovIdx} identifican el marcador frente al flag
     * {@code --enemy TYPE,IDX,X,Y,Z}. {@code ovType == null} (y {@code ovIdx == -1})
     * significa "este objeto NO se puede mover": el binario solo parchea goombas,
     * spawners, bob-ombs y el koopa, así que chain chomp, king bob-omb, bombas de
     * agua, buddies y bolas de bolos se dibujan como referencia y nada más.
     *
     * <p>El IDX es el índice DENTRO DEL TIPO en orden de aparición en
     * {@code levels/bob/areas/1/macro.inc.c} (el koopa viene del
     * {@code OBJECT_WITH_ACTS} de {@code levels/bob/script.c} y, como los actos
     * filtran los spawn infos, siempre es el 0).
     */
    public record Marker(Kind kind, double x, double z, String tag,
                         String ovType, int ovIdx) {
        /** Marcador fijo: no arrastrable, solo referencia visual. */
        public Marker(Kind kind, double x, double z, String tag) {
            this(kind, x, z, tag, null, -1);
        }

        public boolean movable() {
            return ovType != null;
        }

        /** Clave estable del override: "goomba/1". */
        public String ovKey() {
            return ovType == null ? "" : ovType + "/" + ovIdx;
        }
    }

    // ── Objetos presentes en todos los actos (macro.inc.c) ─────
    private static final Marker[] ALWAYS = {
        // chain chomp + su puerta (la puerta viene de script_func_local_1)
        new Marker(Kind.CHAIN_CHOMP, 260,   1920, null),
        new Marker(Kind.GATE,        1456,   446, null),

        // goombas sueltos — macro.inc.c líneas 5-6, en ese orden
        new Marker(Kind.GOOMBA, -2713, 5778, null, OV_GOOMBA, 0),
        new Marker(Kind.GOOMBA,  -342, 5433, null, OV_GOOMBA, 1),

        // spawners de trío: cada uno suelta 3 goombas, de ahí el tag "3"
        new Marker(Kind.GOOMBA_TRIPLET,  3640, 6280, "3", OV_SPAWNER, 0),
        new Marker(Kind.GOOMBA_TRIPLET,  6060, 2000, "3", OV_SPAWNER, 1),
        new Marker(Kind.GOOMBA_TRIPLET, -6050, 1250, "3", OV_SPAWNER, 2),

        // bob-ombs enemigos (macro_bobomb). El orden ES el índice del override:
        // macro.inc.c los declara en dos bloques (líneas 22-27 y 49-53) y el C
        // los cuenta de corrido al recorrer la lista de macro objects.
        new Marker(Kind.BOBOMB, -3080, -5200, null, OV_BOBOMB,  0),
        new Marker(Kind.BOBOMB, -3688, -3813, null, OV_BOBOMB,  1),
        new Marker(Kind.BOBOMB, -4629, -1772, null, OV_BOBOMB,  2),
        new Marker(Kind.BOBOMB, -3480, -2120, null, OV_BOBOMB,  3),
        new Marker(Kind.BOBOMB, -3800,  -460, null, OV_BOBOMB,  4),
        new Marker(Kind.BOBOMB,  6888, -5608, null, OV_BOBOMB,  5),
        new Marker(Kind.BOBOMB,  2350,  3700, null, OV_BOBOMB,  6),
        new Marker(Kind.BOBOMB, -1750, -2800, null, OV_BOBOMB,  7),
        new Marker(Kind.BOBOMB, -1400,  -950, null, OV_BOBOMB,  8),
        new Marker(Kind.BOBOMB, -2650,  1750, null, OV_BOBOMB,  9),
        new Marker(Kind.BOBOMB, -1900,  3450, null, OV_BOBOMB, 10),
        new Marker(Kind.BOBOMB_STILL, 1127, -2495, null, OV_BOBOMB_STILL, 0),

        // water bomb spawners (lluvia de bombas de agua sobre la montaña)
        new Marker(Kind.WATER_BOMB,  3620,  4800, null),
        new Marker(Kind.WATER_BOMB, -5141,  -743, null),
        new Marker(Kind.WATER_BOMB, -4208, -2036, null),

        // bob-omb buddies: inofensivos, pero son referencias visuales claras
        new Marker(Kind.BUDDY, -5723, 6017, null),
        new Marker(Kind.BUDDY, -6250, 6680, null),
    };

    /**
     * Bolas de bolos. Los spawners cambian de comportamiento según el acto
     * (bhvBobBowlingBallSpawner en actos 1-2, bhvTtmBowlingBallSpawner en 3-6) pero las
     * posiciones son idénticas, así que para el plano da igual el acto.
     */
    private static final Marker[] BOWLING_ALWAYS = {
        new Marker(Kind.BOWLING_BALL, 1535, -5561, null),
        new Marker(Kind.BOWLING_BALL,  524, -5400, null),
        new Marker(Kind.BOWLING_BALL, -993, -3565, null),
        new Marker(Kind.BOWLING_BALL, -785, -4301, null),
    };
    /** bhvPitBowlingBall extra, declarada con ACT_2|ACT_3|ACT_4|ACT_5|ACT_6. */
    private static final Marker BOWLING_ACT2_PLUS =
        new Marker(Kind.BOWLING_BALL, -93, -3414, null);

    /**
     * Marcadores a dibujar para un acto (1-6).
     *
     * <p>Lo que NO está aquí y existe en el nivel: los goombas que el chain chomp o los
     * spawners generan en runtime (posición dinámica), las bombas de agua ya lanzadas,
     * y los objetos no hostiles (cajas, cañones cerrados, monedas, carteles, postes,
     * plataformas). Se dejan fuera a propósito: el plano es para ver amenazas y spawns,
     * no para replicar el nivel.
     */
    public static List<Marker> enemiesFor(int act) {
        List<Marker> out = new ArrayList<>(ALWAYS.length + 8);
        for (Marker m : ALWAYS) out.add(m);
        for (Marker m : BOWLING_ALWAYS) out.add(m);
        if (act >= 2) out.add(BOWLING_ACT2_PLUS);

        if (act == 1) {
            // bhvKingBobomb, ACT_1
            out.add(new Marker(Kind.KING_BOBOMB, 1636, -5567, null));
        }
        // Los dos koopas son idx 0 cada uno: el filtro de actos deja un solo spawn
        // info con bhvKoopa en la lista, y el C numera sobre lo que llega a
        // spawn_objects_from_info() (ver koopaIdx en object_list_processor.c).
        if (act == 2) {
            // bhvKoopa con behParam 0x01020000, ACT_2 → Koopa the Quick
            out.add(new Marker(Kind.KOOPA_QUICK, -4004, 5221, null, OV_KOOPA, 0));
        }
        if (act >= 3) {
            // bhvKoopa con behParam 0x00010000, ACT_3..ACT_6 → koopa normal
            out.add(new Marker(Kind.KOOPA, 3400, 6500, null, OV_KOOPA, 0));
        }
        return out;
    }
}
