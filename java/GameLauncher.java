import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class GameLauncher {

    /** Default env id registered in gymnasium_env/__init__.py */
    public static final String DEFAULT_ENV_ID = "gymnasium_env/Killer-v0";

    /**
     * Valor de --spawn-mode del runner. DEFAULT = no emitir el flag.
     *
     * <p>Son los dos únicos modos que acepta {@code gymnasium_env/runner.py}
     * ({@code choices=['default','fixed']}): añadir aquí uno que el runner no
     * conozca haría que argparse abortara el lanzamiento.
     */
    public enum SpawnMode {
        DEFAULT("default"),
        FIXED("fixed");

        private final String flag;
        SpawnMode(String flag) { this.flag = flag; }
        public String flag() { return flag; }
    }

    /**
     * Un override de posición de enemigo: {@code --enemy TYPE,IDX,X,Y,Z}.
     *
     * <p>{@code type} es uno de los nombres CLI ({@code goomba}, {@code spawner},
     * {@code bobomb}, {@code bobomb_still}, {@code koopa} — ver
     * {@code BobMap.OV_*}) e {@code idx} el índice dentro de ese tipo.
     *
     * <p>{@code y == null} significa auto-floor: se emite el literal {@code auto} y
     * el binario resuelve la altura con {@code find_floor()}. Se usa {@code Double}
     * y no NaN (como en {@code spawns}) porque aquí no hay firma {@code double[]}
     * que respetar y un null es más difícil de ignorar por accidente.
     */
    public record EnemyOverride(String type, int idx, double x, Double y, double z) {}

    /**
     * Configuration handed to the Python RL runner.
     * One single Python process drives the N game instances.
     *
     * <p>Campos de spawn (todos opcionales; null / vacío = no emitir el flag):
     * <ul>
     *   <li>{@code spawns}: cada entrada es {X, Y, Z, YAW}. Y = {@link Double#NaN}
     *       significa "sin Y", y el runner la manda como campo vacío para que el
     *       binario C la resuelva con find_floor(). Se usa NaN y no un Double porque
     *       la firma acordada con el launcher es {@code double[]}.</li>
     * </ul>
     *
     * <p>{@code enemiesPerInstance}: overrides de enemigos indexados por instancia.
     * La clave {@code -1} es el conjunto COMÚN (sale como {@code --enemy}, lo aplica
     * el runner a todas las instancias); las claves {@code 0..N-1} son por instancia
     * y salen como {@code --enemy-set K:...}. Mapa null o vacío = ningún flag.
     */
    public record TrainingConfig(
        String  envId,
        String  courseId,
        int     starId,
        double  speed,
        int     instances,
        boolean render,
        String  mode,        // "train" | "eval"
        int     episodes,
        int     maxSteps,
        String  algo,
        String  shmPrefix,
        SpawnMode      spawnMode,
        List<double[]> spawns,
        boolean        noMusic,
        java.util.Map<Integer, List<EnemyOverride>> enemiesPerInstance
    ) {
        /** Atajo para las rutas que no tocan spawn: mantiene el warp del juego. */
        public TrainingConfig(String envId, String courseId, int starId, double speed,
                              int instances, boolean render, String mode, int episodes,
                              int maxSteps, String algo, String shmPrefix) {
            this(envId, courseId, starId, speed, instances, render, mode, episodes,
                 maxSteps, algo, shmPrefix,
                 SpawnMode.DEFAULT, List.of(), false, java.util.Map.of());
        }

        /** Atajo para las rutas con spawn pero sin overrides de enemigos. */
        public TrainingConfig(String envId, String courseId, int starId, double speed,
                              int instances, boolean render, String mode, int episodes,
                              int maxSteps, String algo, String shmPrefix,
                              SpawnMode spawnMode, List<double[]> spawns,
                              boolean noMusic) {
            this(envId, courseId, starId, speed, instances, render, mode, episodes,
                 maxSteps, algo, shmPrefix, spawnMode, spawns, noMusic,
                 java.util.Map.of());
        }
    }

    /** Project root: the directory that contains build/, gymnasium_env/, java/ ... */
    public static File projectRoot() {
        try {
            return new File(
                GameLauncher.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI()
            ).getParentFile();
        } catch (Exception e) {
            return null;
        }
    }

    public static File findBinary() {
        File root = projectRoot();
        if (root == null) return null;
        return root.toPath().resolve("build/us_pc/sm64.us").toFile();
    }

    /** Prefer the project venv interpreter; fall back to whatever python3 is on PATH. */
    public static String findPython() {
        File root = projectRoot();
        if (root != null) {
            String[] candidates = { ".venv/bin/python3", "venv/bin/python3" };
            for (String c : candidates) {
                File f = root.toPath().resolve(c).toFile();
                if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
            }
        }
        return "python3";
    }

    /**
     * Builds the exact CLI contract consumed by gymnasium_env.runner.
     * Java never spawns the game binary in RL mode — Python owns every instance.
     */
    public static List<String> buildTrainingCommand(TrainingConfig cfg) {
        File binary = findBinary();
        String binaryPath = (binary != null) ? binary.getAbsolutePath() : "build/us_pc/sm64.us";

        List<String> args = new ArrayList<>();
        args.add(findPython());
        args.add("-u");
        args.add("-m");
        args.add("gymnasium_env.runner");
        args.add("--env");        args.add(cfg.envId());
        args.add("--binary");     args.add(binaryPath);
        args.add("--shm-prefix"); args.add(cfg.shmPrefix());
        args.add("--instances");  args.add(String.valueOf(cfg.instances()));
        args.add("--level");      args.add(cfg.courseId());
        args.add("--star");       args.add(String.valueOf(cfg.starId()));
        args.add("--speed");      args.add(String.format(java.util.Locale.ROOT, "%.1f", cfg.speed()));
        args.add("--episodes");   args.add(String.valueOf(cfg.episodes()));
        args.add("--max-steps");  args.add(String.valueOf(cfg.maxSteps()));
        args.add("--algo");       args.add(cfg.algo());
        args.add("--mode");       args.add(cfg.mode());
        if (cfg.render()) args.add("--render");
        if (cfg.noMusic()) args.add("--no-music");
        appendSpawnArgs(args, cfg);
        appendEnemyArgs(args, cfg);
        return args;
    }

    /**
     * Flags de spawn. En modo default no se emite NADA (ni --spawn-mode), porque el
     * runner ya trata la ausencia del flag como "usa el warp del nivel"; mandar
     * "--spawn-mode default" sería ruido equivalente.
     *
     * <p>Cada bloque va condicionado a su propio dato y no al modo: así una lista de
     * spawns vacía en modo fixed llega al runner, que es quien tiene la validación
     * cruzada (--spawn-mode fixed sin --spawn aborta con mensaje claro). Duplicar esa
     * validación aquí solo crearía dos sitios donde se puede quedar desincronizada.
     */
    private static void appendSpawnArgs(List<String> args, TrainingConfig cfg) {
        SpawnMode mode = (cfg.spawnMode() == null) ? SpawnMode.DEFAULT : cfg.spawnMode();
        if (mode == SpawnMode.DEFAULT) return;

        args.add("--spawn-mode"); args.add(mode.flag());

        if (cfg.spawns() != null) {
            for (double[] s : cfg.spawns()) {
                if (s == null || s.length < 4) continue;
                args.add("--spawn");
                args.add(num(s[0]) + "," + (Double.isNaN(s[1]) ? "" : num(s[1]))
                         + "," + num(s[2]) + "," + num(s[3]));
            }
        }
    }

    /**
     * Flags de enemigos. Clave -1 → {@code --enemy TYPE,IDX,X,Y,Z} (común a todas las
     * instancias); clave K ≥ 0 → {@code --enemy-set K:TYPE,IDX,X,Y,Z}.
     *
     * <p>Las claves se emiten ordenadas (el -1 primero) para que el comando sea
     * reproducible: con un HashMap el orden de iteración puede cambiar entre JVMs y
     * dos lanzamientos idénticos imprimirían líneas distintas en la terminal.
     *
     * <p>Las claves ≥ instances se descartan aquí: el runner aborta si un
     * {@code --enemy-set} apunta a una instancia que no existe, y es mejor ignorar un
     * override huérfano (bajar el número de instancias en la UI no borra los que ya
     * había) que no poder lanzar.
     */
    private static void appendEnemyArgs(List<String> args, TrainingConfig cfg) {
        java.util.Map<Integer, List<EnemyOverride>> per = cfg.enemiesPerInstance();
        if (per == null || per.isEmpty()) return;

        List<Integer> keys = new ArrayList<>(per.keySet());
        java.util.Collections.sort(keys);
        for (Integer key : keys) {
            if (key == null) continue;
            int k = key;
            if (k >= cfg.instances()) continue;
            List<EnemyOverride> list = per.get(key);
            if (list == null) continue;
            for (EnemyOverride ov : list) {
                if (ov == null || ov.type() == null || ov.idx() < 0) continue;
                String body = ov.type() + "," + ov.idx() + "," + num(ov.x()) + ","
                            + (ov.y() == null ? "auto" : num(ov.y())) + "," + num(ov.z());
                if (k < 0) {
                    args.add("--enemy");
                    args.add(body);
                } else {
                    args.add("--enemy-set");
                    args.add(k + ":" + body);
                }
            }
        }
    }

    /** Locale.ROOT obligatorio: con locale es_ES el separador sería "," y rompería el CSV. */
    private static String num(double v) {
        return String.format(java.util.Locale.ROOT, "%.3f", v);
    }

}
