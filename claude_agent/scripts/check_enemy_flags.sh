#!/bin/bash
# Verifica, SIN abrir la UI, qué línea de comando produce
# GameLauncher.buildTrainingCommand() con overrides de enemigos.
#
# Por qué existe: los flags --enemy / --enemy-set son un contrato de texto con
# gymnasium_env/runner.py (y de ahí con el binario C). Un cambio de formato
# compila igual de bien y solo se nota al lanzar un entrenamiento, así que este
# script imprime los flags para poder leerlos de un vistazo.
#
# No necesita JavaFX: GameLauncher no importa nada de javafx, se compila el
# harness contra las clases ya compiladas de java/.
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT

if [ ! -f "$ROOT/java/GameLauncher.class" ]; then
    echo "GameLauncher.class no existe; ejecuta antes claude_agent/scripts/compile_java.sh"
    exit 1
fi

cat > "$OUT/EnemyFlagsCheck.java" <<'EOF'
import java.util.*;

public class EnemyFlagsCheck {

    static GameLauncher.TrainingConfig cfg(
            int instances, Map<Integer, List<GameLauncher.EnemyOverride>> enemies) {
        return new GameLauncher.TrainingConfig(
            GameLauncher.DEFAULT_ENV_ID, "9", 1, 5.0, instances, true,
            "train", 5, 3000, "connect", "rl_test",
            GameLauncher.SpawnMode.FIXED,
            List.of(new double[] { -6558, Double.NaN, 6464, 135 }),
            null, null, null, true, enemies);
    }

    static void dump(String title, GameLauncher.TrainingConfig c) {
        System.out.println("── " + title + " ──");
        List<String> args = GameLauncher.buildTrainingCommand(c);
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.startsWith("--enemy")) {
                System.out.println("  " + a + " " + args.get(++i));
            }
        }
        System.out.println("  (comando completo: " + String.join(" ", args) + ")");
        System.out.println();
    }

    public static void main(String[] a) {
        // 1) Por instancia: inst 0 mueve dos goombas, inst 1 un bobomb con Y fija.
        //    La clave 5 apunta a una instancia que no existe (instances=2) y debe
        //    desaparecer: el runner abortaría con --enemy-set 5:...
        Map<Integer, List<GameLauncher.EnemyOverride>> per = new TreeMap<>();
        per.put(0, List.of(
            new GameLauncher.EnemyOverride("goomba", 0, -2000.0, null, 5000.0),
            new GameLauncher.EnemyOverride("goomba", 1, -100.5, null, 4800.25)));
        per.put(1, List.of(
            new GameLauncher.EnemyOverride("bobomb", 3, -3480.0, 891.0, -2120.0)));
        per.put(5, List.of(
            new GameLauncher.EnemyOverride("koopa", 0, 0.0, null, 0.0)));
        dump("por instancia (--enemy-set), instances=2", cfg(2, per));

        // 2) Común a todas: clave -1 → --enemy, sin prefijo de instancia.
        Map<Integer, List<GameLauncher.EnemyOverride>> all = new TreeMap<>();
        all.put(-1, List.of(
            new GameLauncher.EnemyOverride("spawner", 2, -6050.0, null, 1250.0),
            new GameLauncher.EnemyOverride("bobomb_still", 0, 1127.0, 2897.0, -2495.0),
            new GameLauncher.EnemyOverride("koopa", 0, 3400.0, null, 6500.0)));
        dump("común a todas (--enemy), instances=4", cfg(4, all));

        // 3) Sin overrides: ni un flag.
        dump("mapa vacío", cfg(2, Map.of()));
    }
}
EOF

javac -Xlint:all -cp "$ROOT/java" -d "$OUT" "$OUT/EnemyFlagsCheck.java" || exit 1
java -cp "$ROOT/java:$OUT" EnemyFlagsCheck
