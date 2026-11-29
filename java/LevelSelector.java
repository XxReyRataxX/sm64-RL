import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.*;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Rectangle;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.TextAlignment;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

public class LevelSelector extends Application {

    // ── Palette (green tech) ───────────────────────────────────
    private static final String BG      = "#060E08";
    private static final String SURFACE = "#0C1510";
    private static final String SURF_H  = "#132018";
    private static final String BORDER  = "#1E3024";
    private static final String TEXT1   = "#D8EFD8";
    private static final String TEXT2   = "#4D7255";
    private static final String ACCENT  = "#3DB060";
    private static final String ACCENT2 = "#52C875";

    private static final String TERM_BG   = "#030804";
    private static final String TERM_TEXT = "#3DB060";
    private static final String TERM_DIM  = "#1E4028";

    // ── Levels ─────────────────────────────────────────────────
    private static final Level[] LEVELS = {
        new Level("Bob-omb Battlefield", "Course 1", "9", new Star[] {
            new Star("Big Bob-omb on the Summit",       1),
            new Star("Footrace with Koopa the Quick",   2),
            new Star("Shoot to the Island in the Sky",  3),
            new Star("Find the 8 Red Coins",            4),
            new Star("Mario Wings to the Sky",          5),
            new Star("Behind Chain Chomp's Gate",       6)
        })
    };

    // ── Layout constants ───────────────────────────────────────
    /**
     * Window width. Was 480 while the body was a single column of combos; the spawn
     * section needs the coord table and the 280px map side by side, and 480 left only
     * ~124px for the table (three coord fields do not fit). 640 = 28px padding × 2 +
     * 288 controls + 14 gap + 282 map.
     */
    private static final int W           = 640;
    /**
     * Natural height of the window with the terminal collapsed (title bar 48 + body +
     * 1px border top/bottom). The RL-only body was 497; the spawn section adds ~354
     * (mode row 27 + map 282 + hint + margins), hence 856. If the body grows again and
     * gets clipped at the bottom, this is the number to raise — the scene height is
     * fixed, so nothing scrolls on its own.
     */
    private static final int BASE_H      = 856;
    private static final int TERM_H      = 160;

    // ── RL defaults (no RL algorithm wired yet) ────────────────
    private static final int    RL_EPISODES  = 5;
    private static final int    RL_MAX_STEPS = 3000;
    // Value for the runner's --algo flag. "connect" is not an algorithm: it only
    // opens the bridge, waits for the level to load and keeps the game alive.
    private static final String RL_ALGO_ARG  = "connect";

    // ── State ──────────────────────────────────────────────────
    private ComboBox<String> levelCombo;
    private ComboBox<String> starCombo;
    private ComboBox<String>          modeCombo;
    private ToggleButton              renderToggle;
    private CheckBox                  muteMusicCheck;
    private final java.util.List<Process> activeProcesses = new java.util.ArrayList<>();
    private Spinner<Integer> rlSpeedSpinner;
    private Label            loadHint;
    private Spinner<Integer> instancesSpinner;
    private Label            instancesHint;
    private Label            launchHint;
    // Spawn section
    private ComboBox<String> spawnModeCombo;
    private Canvas           mapCanvas;
    private GridPane         legendBox;
    private Label            spawnHint;
    private VBox             defaultPanel, fixedPanel;
    private VBox             fixedRows;
    private final List<SpawnRow> fixedRowList = new ArrayList<>();
    private int              selectedFixedRow = 0;
    /** Fila de spawn que se está arrastrando en el plano; -1 = ninguna. */
    private int              draggingFixedRow = -1;
    // Enemy-override section (shares the spawn map; see EDIT_* below)
    private ToggleButton     editMarioBtn, editEnemyBtn;
    private VBox             enemyPanel, enemyRows;
    private HBox             enemyTargetBox;
    private ComboBox<String> enemyInstCombo;
    private CheckBox         enemyAllCheck;
    private Label            enemyHint;
    /**
     * Overrides por instancia. Clave -1 = conjunto común (--enemy); 0..N-1 = por
     * instancia (--enemy-set). El LinkedHashMap interno mantiene el orden de creación,
     * así la lista de la UI no baila cada vez que se arrastra un enemigo.
     */
    private final java.util.Map<Integer, java.util.LinkedHashMap<String, GameLauncher.EnemyOverride>>
            enemyOverrides = new java.util.HashMap<>();
    /** Marcador seleccionado en el plano, como "bobomb/3"; null = ninguno. */
    private String  selectedEnemyKey;
    private boolean draggingEnemy;
    /**
     * Quién tiene el foco de edición. Es LA fuente de verdad del enrutado: los
     * handlers del plano, el dibujado y la visibilidad de paneles preguntan por este
     * campo y nunca por {@code editEnemyBtn.isSelected()}.
     *
     * <p>Antes se leía el ToggleButton directamente y eso era un bug: al pulsar el
     * botón YA activo el ToggleGroup pasa por un estado intermedio con
     * {@code selectedToggle == null}, y en esa ventana los dos botones están apagados
     * — cualquier redibujado disparado por los listeners de estilo de los propios
     * botones pintaba la capa de Mario estando en modo enemigos.
     */
    private EditFocus focus = EditFocus.MARIO;
    /**
     * Mientras se repuebla el combo de instancias sus listeners no deben reconstruir
     * nada: {@code getItems().setAll()} deja la selección en -1 antes del select()
     * final, y una reconstrucción en ese hueco listaba los overrides de la instancia 0
     * con el combo mostrando otra cosa.
     */
    private boolean refreshingInstances;
    /** CSS compartido con los diálogos: un Dialog no hereda el stylesheet de la Scene. */
    private String  cssUri;
    private TextArea         terminal;
    private VBox             terminalPane;
    private Rectangle        windowClip;
    private double           dragX, dragY;

    // ══════════════════════════════════════════════════════════

    @Override
    public void start(Stage stage) {
        stage.initStyle(StageStyle.TRANSPARENT);

        BorderPane root = new BorderPane();
        root.setStyle(
            "-fx-background-color: " + BG + ";" +
            "-fx-border-color: " + BORDER + ";" +
            "-fx-border-width: 1;"
        );

        windowClip = new Rectangle(W, BASE_H);
        windowClip.setArcWidth(16);
        windowClip.setArcHeight(16);
        root.setClip(windowClip);

        root.setTop(buildTitleBar(stage));
        root.setCenter(buildBody(stage));
        root.setBottom(buildTerminalPane());

        Scene scene = new Scene(root, W, BASE_H);
        scene.setFill(Color.TRANSPARENT);
        scene.getStylesheets().add(cssUri());

        stage.setOnCloseRequest(e -> { e.consume(); shutdownAndExit(); });

        stage.setScene(scene);
        stage.show();
    }

    // ── Embedded CSS ───────────────────────────────────────────
    /** El data-URI se cachea: lo usan la Scene y cada diálogo de edición. */
    private String cssUri() {
        if (cssUri == null) {
            cssUri = "data:text/css;base64,"
                   + Base64.getEncoder().encodeToString(
                         buildCSS().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return cssUri;
    }

    private String buildCSS() {
        return
            ".combo-box { -fx-background-color:" + SURFACE + "; -fx-border-color:" + BORDER + ";" +
            "  -fx-font-family:monospace; -fx-font-size:13px; }\n" +
            ".combo-box .list-cell { -fx-background-color:" + SURFACE + "; -fx-text-fill:" + TEXT1 + ";" +
            "  -fx-font-family:monospace; -fx-font-size:13px; -fx-padding:6px 10px; }\n" +
            ".combo-box-popup .list-view { -fx-background-color:" + SURFACE + "; -fx-border-color:" + BORDER + "; }\n" +
            ".combo-box-popup .list-cell:hover { -fx-background-color:" + SURF_H + "; }\n" +
            ".combo-box-popup .list-cell:selected,.combo-box-popup .list-cell:selected:hover" +
            "  { -fx-background-color:" + SURF_H + "; }\n" +
            ".combo-box .arrow-button { -fx-background-color:" + SURFACE + "; }\n" +
            ".combo-box .arrow { -fx-background-color:" + TEXT2 + "; }\n" +
            ".spinner { -fx-background-color:" + SURFACE + "; -fx-border-color:" + BORDER + ";" +
            "  -fx-border-width:1; -fx-background-radius:4; -fx-border-radius:4;" +
            "  -fx-focus-color:transparent; -fx-faint-focus-color:transparent; }\n" +
            ".spinner .text-field { -fx-background-color:" + SURFACE + "; -fx-text-fill:" + TEXT1 + ";" +
            "  -fx-font-family:monospace; -fx-font-size:13px; -fx-background-insets:0;" +
            "  -fx-highlight-fill:" + BORDER + "; -fx-highlight-text-fill:" + TEXT1 + ";" +
            "  -fx-prompt-text-fill:" + TEXT2 + "; }\n" +
            ".spinner .increment-arrow-button,.spinner .decrement-arrow-button" +
            "  { -fx-background-color:" + SURFACE + "; -fx-background-insets:0; }\n" +
            ".spinner .increment-arrow-button:hover,.spinner .decrement-arrow-button:hover" +
            "  { -fx-background-color:" + SURF_H + "; }\n" +
            ".spinner .increment-arrow,.spinner .decrement-arrow" +
            "  { -fx-background-color:" + TEXT2 + "; }\n" +
            ".spinner .increment-arrow-button:hover .increment-arrow," +
            ".spinner .decrement-arrow-button:hover .decrement-arrow" +
            "  { -fx-background-color:" + ACCENT + "; }\n" +
            // Spawn section: coord fields, the row scroller and the small checkboxes.
            ".coord { -fx-background-color:" + SURFACE + "; -fx-text-fill:" + TEXT1 + ";" +
            "  -fx-font-family:monospace; -fx-font-size:11px; -fx-padding:2 4 2 4;" +
            "  -fx-border-color:" + BORDER + "; -fx-border-width:1;" +
            "  -fx-background-radius:3; -fx-border-radius:3;" +
            "  -fx-highlight-fill:" + BORDER + "; -fx-highlight-text-fill:" + TEXT1 + ";" +
            "  -fx-prompt-text-fill:" + TEXT2 + ";" +
            "  -fx-focus-color:transparent; -fx-faint-focus-color:transparent; }\n" +
            ".coord:focused { -fx-border-color:" + ACCENT + "; }\n" +
            ".spawn-scroll,.spawn-scroll > .viewport { -fx-background-color:transparent; }\n" +
            ".spawn-scroll { -fx-background-insets:0; -fx-padding:0; -fx-border-color:transparent;" +
            "  -fx-focus-color:transparent; -fx-faint-focus-color:transparent; }\n" +
            ".spawn-scroll .scroll-bar:vertical { -fx-background-color:transparent; -fx-pref-width:6; }\n" +
            ".spawn-scroll .scroll-bar .thumb { -fx-background-color:" + BORDER + "; }\n" +
            ".spawn-scroll .scroll-bar .increment-button," +
            ".spawn-scroll .scroll-bar .decrement-button { -fx-pref-height:0; -fx-padding:0; }\n" +
            // -fx-padding:0 and nothing else on purpose: "-fx-shape:null" is not a legal
            // value and only earns a CSS parse warning on every start-up.
            ".spawn-scroll .scroll-bar .increment-arrow," +
            ".spawn-scroll .scroll-bar .decrement-arrow { -fx-padding:0; }\n" +
            ".spawn-check { -fx-text-fill:" + TEXT1 + "; -fx-font-family:monospace;" +
            "  -fx-font-size:11px; -fx-focus-color:transparent; -fx-faint-focus-color:transparent; }\n" +
            ".spawn-check .box { -fx-background-color:" + SURFACE + ";" +
            "  -fx-border-color:" + BORDER + "; -fx-border-width:1;" +
            "  -fx-background-radius:3; -fx-border-radius:3; }\n" +
            ".spawn-check:selected .mark { -fx-background-color:" + ACCENT + "; }\n" +
            // Diálogo de edición manual de un enemigo. Un Dialog no hereda el
            // stylesheet de la Scene, así que se le añade el mismo data-URI a mano
            // (ver cssUri()) y de ahí que estas reglas vivan en el mismo bloque.
            ".enemy-dialog,.enemy-dialog .header-panel,.enemy-dialog > .button-bar > .container" +
            "  { -fx-background-color:" + SURFACE + "; }\n" +
            ".enemy-dialog .label,.enemy-dialog .header-panel .label" +
            "  { -fx-text-fill:" + TEXT1 + "; -fx-font-family:monospace; -fx-font-size:11px; }\n" +
            ".enemy-dialog .button { -fx-background-color:" + SURF_H + "; -fx-text-fill:" + TEXT1 + ";" +
            "  -fx-font-family:monospace; -fx-font-size:11px;" +
            "  -fx-border-color:" + BORDER + "; -fx-border-width:1;" +
            "  -fx-background-radius:4; -fx-border-radius:4; -fx-cursor:hand; }\n" +
            ".enemy-dialog .button:hover { -fx-text-fill:" + ACCENT2 + "; }\n" +
            ".term { -fx-control-inner-background:" + TERM_BG + "; -fx-text-fill:" + TERM_TEXT + ";" +
            "  -fx-font-family:monospace; -fx-font-size:12px; -fx-background-color:" + TERM_BG + ";" +
            "  -fx-border-color:transparent; -fx-focus-color:transparent; -fx-faint-focus-color:transparent; }\n" +
            ".term .content { -fx-background-color:" + TERM_BG + "; }\n" +
            ".term .scroll-pane { -fx-background-color:" + TERM_BG + "; }\n" +
            ".term .scroll-pane .viewport { -fx-background-color:" + TERM_BG + "; }\n" +
            ".term .scroll-bar { -fx-background-color:" + TERM_BG + "; }\n" +
            ".term .scroll-bar .thumb { -fx-background-color:" + BORDER + "; }\n";
    }

    // ── Title bar ──────────────────────────────────────────────
    private HBox buildTitleBar(Stage stage) {
        Label title = label("SM64 Launcher", 12, TEXT2, false);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Button close = new Button("×");
        close.setStyle(closeStyle(TEXT2));
        close.setOnMouseEntered(e -> close.setStyle(closeStyle(TEXT1)));
        close.setOnMouseExited(e  -> close.setStyle(closeStyle(TEXT2)));
        close.setOnAction(e -> shutdownAndExit());

        HBox bar = new HBox(title, spacer, close);
        bar.setPadding(new Insets(14, 16, 10, 20));
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setStyle("-fx-background-color:transparent;");
        bar.setOnMousePressed(e -> { dragX = e.getSceneX(); dragY = e.getSceneY(); });
        bar.setOnMouseDragged(e -> {
            stage.setX(e.getScreenX() - dragX);
            stage.setY(e.getScreenY() - dragY);
        });
        return bar;
    }

    // ── Body ───────────────────────────────────────────────────
    private VBox buildBody(Stage stage) {
        Label heading = label("Select level", 20, TEXT1, true);
        Label sub     = label("Choose where to start, then launch.", 12, TEXT2, false);
        VBox.setMargin(sub, new Insets(4, 0, 22, 0));

        HBox  levelRow = buildLevelRow();
        HBox  starRow  = buildStarRow();
        VBox.setMargin(starRow, new Insets(10, 0, 0, 0));

        HBox  modeRow  = buildModeRow();
        VBox.setMargin(modeRow, new Insets(10, 0, 0, 0));

        VBox  spawnSection = buildSpawnSection();
        VBox.setMargin(spawnSection, new Insets(14, 0, 0, 0));

        Separator div1 = divider();
        VBox.setMargin(div1, new Insets(20, 0, 18, 0));

        // Single speed control: the 1–100× spinner. No visibility juggling left.
        VBox rlSpeedBox = buildRlSpeedBox();

        VBox instancesSection = buildInstancesSection();
        VBox.setMargin(instancesSection, new Insets(18, 0, 0, 0));

        Separator div2 = divider();
        VBox.setMargin(div2, new Insets(18, 0, 16, 0));

        HBox launchRow = buildLaunchRow(stage);

        VBox body = new VBox(heading, sub, levelRow, starRow, modeRow, spawnSection, div1,
                             rlSpeedBox, instancesSection, div2, launchRow);
        body.setPadding(new Insets(4, 28, 28, 28));
        body.setStyle("-fx-background-color:transparent;");

        updateLoadTexts();
        return body;
    }

    // ── Level row ──────────────────────────────────────────────
    private HBox buildLevelRow() {
        Label lbl = label("Level", 12, TEXT2, false);
        lbl.setMinWidth(54);
        levelCombo = new ComboBox<>();
        for (Level l : LEVELS) levelCombo.getItems().add(l.name + "  (" + l.course + ")");
        levelCombo.getSelectionModel().selectFirst();
        levelCombo.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(levelCombo, Priority.ALWAYS);
        HBox row = new HBox(12, lbl, levelCombo);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    // ── Star row ───────────────────────────────────────────────
    private HBox buildStarRow() {
        Label lbl = label("Star", 12, TEXT2, false);
        lbl.setMinWidth(54);
        starCombo = new ComboBox<>();
        starCombo.setMaxWidth(Double.MAX_VALUE);
        starCombo.setAccessibleText("Star to play in the selected level");
        HBox.setHgrow(starCombo, Priority.ALWAYS);

        // Repopulate stars whenever the level changes
        levelCombo.getSelectionModel().selectedIndexProperty()
            .addListener((obs, o, n) -> populateStars(n.intValue()));
        populateStars(levelCombo.getSelectionModel().getSelectedIndex());

        HBox row = new HBox(12, lbl, starCombo);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private void populateStars(int levelIdx) {
        starCombo.getItems().clear();
        if (levelIdx < 0 || levelIdx >= LEVELS.length) return;
        for (Star s : LEVELS[levelIdx].stars) {
            starCombo.getItems().add(s.id + ".  " + s.name);
        }
        starCombo.getSelectionModel().selectFirst();
    }

    private int selectedStarId() {
        int lvl  = levelCombo.getSelectionModel().getSelectedIndex();
        int star = starCombo.getSelectionModel().getSelectedIndex();
        if (lvl < 0 || lvl >= LEVELS.length) return 1;
        Star[] stars = LEVELS[lvl].stars;
        if (star < 0 || star >= stars.length) return 1;
        return stars[star].id;
    }

    // ── Mode row ───────────────────────────────────────────────
    private static final String MODE_TRAIN  = "Entrenamiento";
    private static final String MODE_EVAL   = "Evaluación";

    private HBox buildModeRow() {
        Label lbl = label("Modo", 12, TEXT2, false);
        lbl.setMinWidth(54);
        modeCombo = new ComboBox<>();
        modeCombo.getItems().addAll(MODE_TRAIN, MODE_EVAL);
        modeCombo.getSelectionModel().selectFirst();   // Entrenamiento por defecto
        modeCombo.setMaxWidth(Double.MAX_VALUE);
        modeCombo.setAccessibleText("Modo de ejecución");
        HBox.setHgrow(modeCombo, Priority.ALWAYS);
        HBox row = new HBox(12, lbl, modeCombo);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    // ══════════════════════════════════════════════════════════
    // Spawn section — controls on the left, top-down map on the right
    // ══════════════════════════════════════════════════════════
    /**
     * Los dos únicos modos de spawn. Coinciden 1:1 con
     * {@code choices=['default','fixed']} de {@code --spawn-mode} en
     * {@code gymnasium_env/runner.py}: ofrecer en la UI un modo que el runner no
     * conoce acaba en un argparse abortando el lanzamiento.
     */
    private static final String SP_DEFAULT = "Default del juego";
    private static final String SP_FIXED   = "Punto fijo";

    /** Side of the map in pixels. 280 over a ±8000 bbox → 17.5px per 1000 units. */
    private static final double MAP_PX = 280;
    /** Width of the controls column; see the W javadoc for how the 640 breaks down. */
    private static final double LEFT_W = 288;

    // Map colours (not in the palette above: they are data colours, not chrome)
    private static final String MAP_BG    = "#030804";
    private static final String MAP_AXIS  = "#1C3524";
    private static final String WARP_COL  = "#7A8A7E";
    private static final String SPAWN_COL = "#FFD400";

    private VBox buildSpawnSection() {
        spawnModeCombo = new ComboBox<>();
        spawnModeCombo.getItems().addAll(SP_DEFAULT, SP_FIXED);
        spawnModeCombo.getSelectionModel().selectFirst();
        spawnModeCombo.setPrefWidth(176);
        spawnModeCombo.setMaxWidth(176);
        spawnModeCombo.setAccessibleText("Cómo se decide dónde aparece Mario en cada instancia");

        mapCanvas = new Canvas(MAP_PX, MAP_PX);
        mapCanvas.setAccessibleText("Plano superior de Bob-omb Battlefield con enemigos y puntos de aparición");
        mapCanvas.setOnMousePressed(this::onMapPressed);
        mapCanvas.setOnMouseDragged(this::onMapDragged);
        mapCanvas.setOnMouseReleased(e -> endMapDrag());
        StackPane mapFrame = new StackPane(mapCanvas);
        mapFrame.setStyle("-fx-border-color:" + BORDER + "; -fx-border-width:1;");
        mapFrame.setMinSize(MAP_PX + 2, MAP_PX + 2);
        mapFrame.setMaxSize(MAP_PX + 2, MAP_PX + 2);

        defaultPanel = buildDefaultPanel();
        fixedPanel   = buildFixedPanel();
        enemyPanel   = buildEnemyPanel();
        // StackPane + managed(false) on the hidden panels: the section's height follows
        // the visible panel only, instead of always reserving room for the tallest.
        StackPane panels = new StackPane(defaultPanel, fixedPanel, enemyPanel);
        panels.setAlignment(Pos.TOP_LEFT);

        // Lo último que se construye: su constructor registra listeners que llaman a
        // applyEditFocus()/rebuildEnemyRows(), y esos necesitan el canvas y los tres
        // paneles ya en pie. Cuando esta fila se montaba primero, los listeners se
        // disparaban contra campos todavía null y sobrevivían solo por los guardas
        // "if (x == null) return" repartidos por la clase.
        HBox modeRow = buildEditModeRow();

        legendBox = new GridPane();
        legendBox.setHgap(6);
        legendBox.setVgap(2);

        VBox left = new VBox(8, panels, legendBox);
        left.setMinWidth(LEFT_W);
        left.setPrefWidth(LEFT_W);
        left.setMaxWidth(LEFT_W);

        HBox content = new HBox(14, left, mapFrame);
        content.setAlignment(Pos.TOP_LEFT);

        spawnHint = label("", 11, TEXT2, false);

        spawnModeCombo.getSelectionModel().selectedItemProperty()
            .addListener((obs, o, n) -> applyEditFocus());
        // The act decides which enemies exist (king bob-omb act 1, KtQ act 2, …)
        starCombo.getSelectionModel().selectedIndexProperty()
            .addListener((obs, o, n) -> onActChanged());

        VBox box = new VBox(8, modeRow, content, spawnHint);
        box.setStyle("-fx-background-color:transparent;");
        applyEditFocus();
        return box;
    }

    /**
     * Cambio de estrella = cambio de acto = otra lista de enemigos.
     *
     * <p>Se podan los overrides que ya no tienen marcador: el koopa solo existe en los
     * actos ≥ 2 y un {@code koopa/0} creado en el acto 2 seguía en el mapa al volver al
     * 1, listado en la tabla pero invisible e inseleccionable en el plano (su
     * {@code markerByKey} devolvía null) y, lo peor, se seguía emitiendo como
     * {@code --enemy koopa,0,…} al lanzar un acto donde ese objeto no se spawnea.
     */
    private void onActChanged() {
        pruneOverridesToAct();
        selectedEnemyKey = null;
        draggingEnemy = false;
        rebuildEnemyRows();
    }

    /**
     * Tira los conjuntos que se han quedado sin overrides ("limpiar todos", borrar la
     * última fila, o el podado por acto). Así el keySet de {@code enemyOverrides}
     * significa exactamente "instancias con algún override" y no hay que acordarse de
     * filtrar los vacíos en cada sitio que lo recorre.
     */
    private void purgeEmptyOverrideSets() {
        enemyOverrides.values().removeIf(java.util.Map::isEmpty);
    }

    /** Quita de TODAS las instancias los overrides sin marcador en el acto actual. */
    private void pruneOverridesToAct() {
        java.util.Set<String> valid = new java.util.HashSet<>();
        for (BobMap.Marker m : currentMarkers()) {
            if (m.movable()) valid.add(m.ovKey());
        }
        for (java.util.LinkedHashMap<String, GameLauncher.EnemyOverride> ovs
                 : enemyOverrides.values()) {
            ovs.keySet().retainAll(valid);
        }
    }

    // ══════════════════════════════════════════════════════════
    // Enemy overrides — same canvas, second edit mode
    // ══════════════════════════════════════════════════════════
    /**
     * El plano es UNO. Dos canvas (uno para Mario, otro para enemigos) obligarían a
     * duplicar el dibujo de rejilla/enemigos y a 280px más de alto en una ventana que
     * ya va justa, así que en su lugar hay un conmutador de "qué estoy editando": el
     * click y el arrastre sobre el plano se enrutan según {@link #editingEnemies()}.
     */
    private static final String EDIT_MARIO = "Mario";
    private static final String EDIT_ENEMY = "Enemigos";

    /** Quién recibe los clicks y arrastres del plano. Ver {@link #focus}. */
    private enum EditFocus { MARIO, ENEMY }

    /** Tope duro del binario: ENEMY_OVERRIDE_MAX en src/pc/enemy_override.h. */
    private static final int ENEMY_MAX = 32;

    /** Colores de la capa de enemigos (datos, no cromo). */
    private static final String ENEMY_SEL_COL   = "#FFD400";
    private static final String ENEMY_GHOST_COL = "#5A6B5E";

    private HBox buildEditModeRow() {
        Label lbl = label("Editar", 12, TEXT2, false);
        lbl.setMinWidth(54);

        ToggleGroup grp = new ToggleGroup();
        editMarioBtn = editToggle(EDIT_MARIO, grp);
        editEnemyBtn = editToggle(EDIT_ENEMY, grp);
        editMarioBtn.setSelected(true);
        // Consume el click en el botón ya activo: sin esto el ToggleGroup permite
        // deseleccionar y quedarían los dos apagados (y ningún panel visible).
        grp.selectedToggleProperty().addListener((o, was, is) -> {
            if (is == null) { grp.selectToggle(was); return; }
            setFocus(is == editEnemyBtn ? EditFocus.ENEMY : EditFocus.MARIO);
        });

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox row = new HBox(8, lbl, editMarioBtn, editEnemyBtn, spacer,
                            spawnModeCombo, buildEnemyTargetBox());
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    /** Selector de instancia + "todas": comparten sitio con el combo de spawn mode. */
    private HBox buildEnemyTargetBox() {
        enemyInstCombo = new ComboBox<>();
        enemyInstCombo.setPrefWidth(84);
        enemyInstCombo.setMaxWidth(84);
        enemyInstCombo.setAccessibleText("Instancia cuyos enemigos se están editando");
        enemyInstCombo.getSelectionModel().selectedIndexProperty()
            .addListener((o, a, b) -> onEnemyTargetChanged());

        enemyAllCheck = new CheckBox("todas");
        enemyAllCheck.getStyleClass().add("spawn-check");
        enemyAllCheck.setAccessibleText(
            "Aplicar los overrides a todas las instancias en vez de a una sola");
        enemyAllCheck.selectedProperty().addListener((o, a, b) -> {
            enemyInstCombo.setDisable(b);
            onEnemyTargetChanged();
        });

        HBox box = new HBox(6, enemyInstCombo, enemyAllCheck);
        box.setAlignment(Pos.CENTER_LEFT);
        box.setVisible(false);
        box.setManaged(false);
        enemyTargetBox = box;
        refreshEnemyInstances();
        return box;
    }

    private ToggleButton editToggle(String text, ToggleGroup grp) {
        ToggleButton b = new ToggleButton(text);
        b.setToggleGroup(grp);
        b.setStyle(editToggleStyle(false));
        b.setFocusTraversable(false);
        b.selectedProperty().addListener((o, a, on) -> b.setStyle(editToggleStyle(on)));
        return b;
    }

    private String editToggleStyle(boolean on) {
        return "-fx-background-color:" + (on ? SURF_H : SURFACE) + ";" +
               "-fx-text-fill:" + (on ? ACCENT2 : TEXT2) + ";" +
               "-fx-font-family:monospace; -fx-font-size:11px;" +
               "-fx-border-color:" + (on ? ACCENT : BORDER) + "; -fx-border-width:1;" +
               "-fx-background-radius:5; -fx-border-radius:5;" +
               "-fx-cursor:hand; -fx-padding:3 9 3 9;" +
               "-fx-focus-color:transparent; -fx-faint-focus-color:transparent;";
    }

    private boolean editingEnemies() {
        return focus == EditFocus.ENEMY;
    }

    /**
     * Único punto de cambio de foco. Corta cualquier arrastre en curso antes de
     * conmutar: si no, un arrastre empezado en una capa seguía vivo en la otra y el
     * siguiente {@code MOUSE_DRAGGED} movía el objeto equivocado (el enemigo
     * seleccionado mientras la UI ya decía "Mario", y viceversa).
     */
    private void setFocus(EditFocus f) {
        if (focus == f) return;
        endMapDrag();
        focus = f;
        applyEditFocus();
    }

    /** Fin de arrastre, venga del ratón o de un cambio de foco/modo. */
    private void endMapDrag() {
        draggingEnemy    = false;
        draggedEnemyKey  = null;
        draggingFixedRow = -1;
    }

    /**
     * Repuebla el combo de instancias cuando cambia el spinner de lanzamientos.
     *
     * <p>El flag {@code refreshingInstances} silencia el listener del combo durante el
     * recambio: {@code setAll()} deja la selección en -1 y el listener reconstruía
     * entonces la tabla con {@code activeEnemyKey() == 0}, de modo que al bajar el
     * número de instancias se veía un parpadeo con los overrides de otra instancia.
     */
    private void refreshEnemyInstances() {
        if (enemyInstCombo == null) return;
        int n = instanceCount();
        int keep = enemyInstCombo.getSelectionModel().getSelectedIndex();
        refreshingInstances = true;
        try {
            enemyInstCombo.getItems().setAll(instanceLabels(n));
            enemyInstCombo.getSelectionModel().select(Math.max(0, Math.min(keep, n - 1)));
        } finally {
            refreshingInstances = false;
        }
    }

    /** Cambio de instancia / de "todas": otro conjunto de overrides en pantalla. */
    private void onEnemyTargetChanged() {
        if (refreshingInstances) return;
        endMapDrag();
        selectedEnemyKey = null;
        rebuildEnemyRows();
    }

    private static List<String> instanceLabels(int n) {
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add("inst " + i);
        return out;
    }

    /** Clave del mapa que se está editando: -1 con "todas" marcado. */
    private int activeEnemyKey() {
        if (enemyAllCheck != null && enemyAllCheck.isSelected()) return -1;
        if (enemyInstCombo == null) return 0;
        return Math.max(0, enemyInstCombo.getSelectionModel().getSelectedIndex());
    }

    /**
     * Overrides del conjunto activo, en SOLO LECTURA.
     *
     * <p>Se separa de {@link #mutableOverrides()} a propósito: con un
     * {@code computeIfAbsent} para todo, cada redibujado en modo Mario (updateEnemyHint
     * se llama desde redrawMap) insertaba un mapa vacío para la instancia activa, así
     * que el keySet de {@code enemyOverrides} dejaba de significar "instancias con
     * overrides" y no se podía razonar sobre él.
     */
    private java.util.Map<String, GameLauncher.EnemyOverride> activeOverrides() {
        java.util.LinkedHashMap<String, GameLauncher.EnemyOverride> m =
            enemyOverrides.get(activeEnemyKey());
        return m == null ? java.util.Map.of() : m;
    }

    /** Igual que {@link #activeOverrides()} pero creando el conjunto: solo al escribir. */
    private java.util.LinkedHashMap<String, GameLauncher.EnemyOverride> mutableOverrides() {
        return enemyOverrides.computeIfAbsent(activeEnemyKey(),
                                              k -> new java.util.LinkedHashMap<>());
    }

    private VBox buildEnemyPanel() {
        Label head = label("Overrides de posición (--enemy)", 11, TEXT2, false);
        HBox cols = new HBox(4, colHeader("objeto", 80), colHeader("X", 52),
                                colHeader("Z", 52), colHeader("Y", 44));

        enemyRows = new VBox(3);
        enemyRows.setStyle("-fx-background-color:transparent;");
        ScrollPane sp = new ScrollPane(enemyRows);
        sp.getStyleClass().add("spawn-scroll");
        sp.setFitToWidth(true);
        sp.setPrefViewportHeight(104);
        sp.setMaxHeight(104);
        sp.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        sp.setFocusTraversable(false);

        Button clear = miniButton("limpiar todos");
        clear.setOnAction(e -> {
            mutableOverrides().clear();
            endMapDrag();
            selectedEnemyKey = null;
            rebuildEnemyRows();
        });
        Button reset = miniButton("quitar sel.");
        reset.setOnAction(e -> {
            if (selectedEnemyKey != null) mutableOverrides().remove(selectedEnemyKey);
            endMapDrag();
            selectedEnemyKey = null;
            rebuildEnemyRows();
        });

        enemyHint = label("", 10, TEXT2, false);
        Label tip = label("Click = selecciona · arrastra = mueve · doble click = X/Y/Z",
                          10, TEXT2, false);

        VBox v = new VBox(5, head, cols, sp, new HBox(6, clear, reset), enemyHint, tip);
        v.setStyle("-fx-background-color:transparent;");
        return v;
    }

    private String spawnModeName() {
        if (spawnModeCombo == null) return SP_DEFAULT;
        String v = spawnModeCombo.getSelectionModel().getSelectedItem();
        return v == null ? SP_DEFAULT : v;
    }

    /**
     * Un solo sitio decide qué panel se ve: {@link #focus} manda, y dentro del modo
     * Mario manda el combo de spawn. Los paneles ocultos van con managed(false) para
     * que la sección mida lo que mide el visible.
     *
     * <p>Se llama también al cambiar de modo de spawn (no solo de foco) porque el
     * cambio de modo invalida un arrastre a medias igual que el cambio de foco.
     */
    private void applyEditFocus() {
        String m = spawnModeName();
        boolean enemies = editingEnemies();
        endMapDrag();
        showPanel(defaultPanel, !enemies && SP_DEFAULT.equals(m));
        showPanel(fixedPanel,   !enemies && SP_FIXED.equals(m));
        showPanel(enemyPanel,   enemies);

        if (spawnModeCombo != null) {
            spawnModeCombo.setVisible(!enemies);
            spawnModeCombo.setManaged(!enemies);
        }
        if (enemyTargetBox != null) {
            enemyTargetBox.setVisible(enemies);
            enemyTargetBox.setManaged(enemies);
        }

        // Entering "punto fijo" with an empty table would show a map with no spawn at
        // all; seed it with the level's own warp so there is always something to drag.
        if (!enemies && SP_FIXED.equals(m) && fixedRowList.isEmpty()) {
            addFixedRow(BobMap.WARP_X, BobMap.WARP_Z, BobMap.WARP_YAW);
        }
        // La selección de enemigo no se arrastra al modo Mario: su aro amarillo es del
        // mismo color que los discos de spawn y, sobre el plano de Mario, parecía un
        // punto de aparición más.
        if (!enemies) selectedEnemyKey = null;
        rebuildEnemyRows();
    }

    /**
     * Reconstruye la lista de overrides de la instancia activa y redibuja.
     *
     * <p>Se regenera entera en cada cambio en vez de parchear filas: son ≤32 filas de
     * cuatro controles y el estado de verdad vive en el mapa, no en los TextField, así
     * que reconstruir elimina de golpe la clase de bugs "la fila dice X y el mapa Y".
     */
    private void rebuildEnemyRows() {
        purgeEmptyOverrideSets();
        if (enemyRows == null) { redrawMap(); return; }
        enemyRows.getChildren().clear();
        enemyRowUi.clear();

        java.util.Map<String, GameLauncher.EnemyOverride> ovs = activeOverrides();
        // La clave seleccionada tiene que seguir existiendo en el conjunto que se acaba
        // de pintar: al cambiar de instancia, de acto o tras un "limpiar", se quedaba
        // apuntando a una fila que ya no está y el aro del plano no se podía quitar
        // (selectEnemy(null) salía por el early-return al comparar claves iguales).
        if (selectedEnemyKey != null && !ovs.containsKey(selectedEnemyKey)
                && markerByKey(selectedEnemyKey) == null) {
            selectedEnemyKey = null;
        }
        for (java.util.Map.Entry<String, GameLauncher.EnemyOverride> en : ovs.entrySet()) {
            enemyRows.getChildren().add(enemyRow(en.getKey(), en.getValue()));
        }
        if (ovs.isEmpty()) {
            enemyRows.getChildren().add(
                label("sin overrides: arrastra un enemigo", 10, TEXT2, false));
        }
        redrawMap();
    }

    /** Controles de una fila, para poder refrescarla sin reconstruir la lista. */
    private record EnemyRowUi(Label name, TextField x, TextField z, TextField y) {}

    private final java.util.Map<String, EnemyRowUi> enemyRowUi = new java.util.HashMap<>();
    /** Mientras se vuelcan valores a los campos, sus listeners no deben re-escribir. */
    private boolean syncingRows;

    private HBox enemyRow(String key, GameLauncher.EnemyOverride ov) {
        // El color sale de selectedEnemyKey y no de TEXT1 fijo: selectEnemy() ignora un
        // cambio a la misma clave, así que una fila recién creada para el enemigo YA
        // seleccionado (el caso normal al arrastrar uno nuevo) se quedaba sin resaltar.
        Label name = label(key, 10, key.equals(selectedEnemyKey) ? ENEMY_SEL_COL : TEXT1, false);
        name.setMinWidth(80);
        name.setMaxWidth(80);

        TextField fx = coordField(ov.x(), 52);
        TextField fz = coordField(ov.z(), 52);
        TextField fy = coordField(0, 44);
        fy.setText(ov.y() == null ? "" : fmtCoord(ov.y()));
        fy.setPromptText("auto");

        // Se escribe al mapa en cada tecla (igual que las filas de spawn): parseD y
        // parseY toleran el texto a medio escribir, así que no hace falta commit.
        for (TextField f : new TextField[] { fx, fz, fy }) {
            f.textProperty().addListener((o, a, b) -> patchOverride(key, fx, fy, fz));
            f.focusedProperty().addListener((o, was, is) -> {
                if (is) selectEnemy(key);
            });
        }

        Button del = miniButton("×");
        del.setOnAction(e -> {
            mutableOverrides().remove(key);
            if (key.equals(selectedEnemyKey)) selectedEnemyKey = null;
            endMapDrag();
            rebuildEnemyRows();
        });

        HBox row = new HBox(4, name, fx, fz, fy, del);
        row.setAlignment(Pos.CENTER_LEFT);
        // selectEnemy y NO rebuildEnemyRows: reconstruir la lista destruiría el
        // TextField sobre el que se acaba de hacer click y el foco se perdería.
        row.setOnMousePressed(e -> selectEnemy(key));
        enemyRowUi.put(key, new EnemyRowUi(name, fx, fz, fy));
        return row;
    }

    /**
     * Cambia la selección marcando solo el nombre de la fila; no toca el árbol.
     *
     * <p>Sin early-return cuando la clave no cambia: tras un {@link #rebuildEnemyRows()}
     * los Label son objetos nuevos y hay que volver a aplicarles el color, que es
     * justo lo que el atajo "misma clave → no hago nada" se saltaba.
     */
    private void selectEnemy(String key) {
        selectedEnemyKey = key;
        for (java.util.Map.Entry<String, EnemyRowUi> en : enemyRowUi.entrySet()) {
            boolean on = en.getKey().equals(key);
            en.getValue().name().setStyle(
                labelStyle(10, on ? ENEMY_SEL_COL : TEXT1, false));
        }
        redrawMap();
    }

    /**
     * Vuelca los tres campos de una fila al mapa sin reconstruir la lista.
     *
     * <p>El guarda {@code enemyRowUi} no es cosmético: los TextField de una fila ya
     * destruida siguen vivos mientras su lambda exista, y si la fila pertenecía a otra
     * instancia (o a otro acto) un evento rezagado escribiría el override en el
     * conjunto que ahora está activo. Solo se acepta la escritura si la fila que la
     * manda es la que está en pantalla.
     */
    private void patchOverride(String key, TextField fx, TextField fy, TextField fz) {
        if (syncingRows) return;
        EnemyRowUi live = enemyRowUi.get(key);
        if (live == null || live.x() != fx) return;
        GameLauncher.EnemyOverride old = activeOverrides().get(key);
        if (old == null) return;
        mutableOverrides().put(key, new GameLauncher.EnemyOverride(
            old.type(), old.idx(),
            clampWorld(parseD(fx, old.x())),
            parseY(fy),
            clampWorld(parseD(fz, old.z()))));
        redrawMap();
    }

    /** Refresca los campos X/Z de una fila tras arrastrar en el plano. */
    private void syncEnemyRow(String key, double x, double z) {
        EnemyRowUi ui = enemyRowUi.get(key);
        if (ui == null) return;
        syncingRows = true;
        try {
            ui.x().setText(fmtCoord(x));
            ui.z().setText(fmtCoord(z));
        } finally {
            syncingRows = false;
        }
    }

    /** Campo Y: vacío (o basura) = auto-floor, que es lo que el C espera por defecto. */
    private static Double parseY(TextField f) {
        if (f == null) return null;
        String t = f.getText() == null ? "" : f.getText().trim();
        if (t.isEmpty() || t.equalsIgnoreCase("auto")) return null;
        try {
            return Double.valueOf(t);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void showPanel(VBox p, boolean on) {
        if (p == null) return;
        p.setVisible(on);
        p.setManaged(on);
    }

    // ── Per-mode panels ───────────────────────────────────────
    private VBox buildDefaultPanel() {
        Label a = label("Sin override: cada instancia usa el warp", 11, TEXT2, false);
        Label b = label("del nivel (" + (int) BobMap.WARP_X + ", " + (int) BobMap.WARP_Z + ").", 11, TEXT2, false);
        Label c = label("El plano solo muestra enemigos.", 11, TEXT2, false);
        VBox v = new VBox(3, a, b, c);
        v.setStyle("-fx-background-color:transparent;");
        return v;
    }

    /** One editable coord row per spawn point; fewer rows than instances = round-robin. */
    private record SpawnRow(HBox node, Label idx, TextField x, TextField z, TextField yaw) {}

    private VBox buildFixedPanel() {
        Label head = label("Puntos (round-robin entre instancias)", 11, TEXT2, false);
        HBox cols = new HBox(4, colHeader("#", 26), colHeader("X", 72),
                                colHeader("Z", 72), colHeader("Yaw°", 56));

        fixedRows = new VBox(4);
        fixedRows.setStyle("-fx-background-color:transparent;");
        ScrollPane sp = new ScrollPane(fixedRows);
        sp.getStyleClass().add("spawn-scroll");
        sp.setFitToWidth(true);
        sp.setPrefViewportHeight(104);
        sp.setMaxHeight(104);
        sp.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        sp.setFocusTraversable(false);

        Button add = miniButton("+ fila");
        add.setOnAction(e -> {
            // New rows clone the last one: adding a point near the previous one and
            // nudging it is the common case, and an empty row would break the preview.
            double[] last = fixedRowList.isEmpty()
                ? new double[] { BobMap.WARP_X, BobMap.WARP_Z, BobMap.WARP_YAW }
                : rowValues(fixedRowList.get(fixedRowList.size() - 1));
            addFixedRow(last[0], last[1], last[2]);
            selectFixedRow(fixedRowList.size() - 1);
            redrawMap();
        });
        Button del = miniButton("− fila");
        del.setOnAction(e -> {
            if (fixedRowList.size() <= 1) return;   // never leave the table empty
            int i = activeFixedRow();
            endMapDrag();
            fixedRows.getChildren().remove(fixedRowList.remove(i).node());
            renumberFixedRows();
            selectFixedRow(Math.min(i, fixedRowList.size() - 1));
            redrawMap();
        });
        Button fill = miniButton("= instancias");
        fill.setOnAction(e -> {
            if (fixedRowList.isEmpty()) addFixedRow(BobMap.WARP_X, BobMap.WARP_Z, BobMap.WARP_YAW);
            while (fixedRowList.size() < instanceCount()) {
                double[] last = rowValues(fixedRowList.get(fixedRowList.size() - 1));
                addFixedRow(last[0], last[1], last[2]);
            }
            redrawMap();
        });

        Label tip = label("Click/arrastra en el plano → X/Z de la fila activa", 10, TEXT2, false);

        VBox v = new VBox(5, head, cols, sp, new HBox(6, add, del, fill), tip);
        v.setStyle("-fx-background-color:transparent;");
        return v;
    }

    private void addFixedRow(double x, double z, double yaw) {
        Label n = label("", 11, TEXT2, false);
        n.setMinWidth(26);
        TextField tx   = coordField(x, 72);
        TextField tz   = coordField(z, 72);
        TextField tyaw = coordField(yaw, 56);

        HBox node = new HBox(4, n, tx, tz, tyaw);
        node.setAlignment(Pos.CENTER_LEFT);
        SpawnRow row = new SpawnRow(node, n, tx, tz, tyaw);
        fixedRowList.add(row);
        fixedRows.getChildren().add(node);

        for (TextField f : new TextField[] { tx, tz, tyaw }) {
            f.textProperty().addListener((obs, o, nv) -> redrawMap());
            f.focusedProperty().addListener((obs, was, is) -> {
                if (is) selectFixedRow(fixedRowList.indexOf(row));
            });
        }
        node.setOnMousePressed(e -> selectFixedRow(fixedRowList.indexOf(row)));

        renumberFixedRows();
        if (fixedRowList.size() == 1) selectFixedRow(0);
    }

    private void renumberFixedRows() {
        for (int i = 0; i < fixedRowList.size(); i++) {
            fixedRowList.get(i).idx().setText("#" + i);
        }
    }

    /**
     * Índice de fila activa SIEMPRE válido.
     *
     * <p>{@code selectedFixedRow} se podía quedar apuntando fuera del rango (quitar
     * filas, o un indexOf() -1 desde el listener de foco de una fila ya borrada), y
     * cada sitio que lo usaba repetía su propio {@code Math.min(...)}. Clamparlo aquí
     * deja un único sitio donde puede fallar.
     */
    private int activeFixedRow() {
        if (fixedRowList.isEmpty()) return -1;
        return Math.max(0, Math.min(selectedFixedRow, fixedRowList.size() - 1));
    }

    /** The active row is the one a canvas click writes into; marked with the accent. */
    private void selectFixedRow(int i) {
        selectedFixedRow = Math.max(0, i);
        for (int k = 0; k < fixedRowList.size(); k++) {
            boolean on = (k == selectedFixedRow);
            fixedRowList.get(k).node().setStyle(
                "-fx-background-color:" + (on ? SURF_H : "transparent") + ";" +
                "-fx-background-radius:4; -fx-padding:1 2 1 2;");
        }
    }

    // ── Reading the controls ──────────────────────────────────
    /** Tolerant parse: a half-typed "-" or "" must not blow up the redraw. */
    private static double parseD(TextField f, double fallback) {
        if (f == null) return fallback;
        try {
            return Double.parseDouble(f.getText().trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static double[] rowValues(SpawnRow r) {
        return new double[] { parseD(r.x(), 0), parseD(r.z(), 0), parseD(r.yaw(), 0) };
    }

    private List<double[]> fixedValues() {
        List<double[]> out = new ArrayList<>();
        for (SpawnRow r : fixedRowList) out.add(rowValues(r));
        return out;
    }

    /**
     * Where every instance would appear right now: {x, z, yaw} indexed by instance.
     * Mirrors spawn_args_for() in gymnasium_env/runner.py, including the round-robin —
     * the preview is useless if it drifts.
     */
    private List<double[]> spawnPoints() {
        List<double[]> out = new ArrayList<>();
        if (!SP_FIXED.equals(spawnModeName())) {
            return out;          // SP_DEFAULT: the game's own warp, nothing to preview
        }
        List<double[]> rows = fixedValues();
        if (rows.isEmpty()) return out;
        int n = instanceCount();
        for (int i = 0; i < n; i++) out.add(rows.get(i % rows.size()));
        return out;
    }

    // ── World ↔ canvas ────────────────────────────────────────
    private static double mapScale() {
        return MAP_PX / (BobMap.WORLD_MAX - BobMap.WORLD_MIN);
    }

    private static double sx(double worldX) {
        return (worldX - BobMap.WORLD_MIN) * mapScale();
    }

    /**
     * +Z goes DOWN on screen on purpose: in SM64 the BoB start (z ≈ +6464) is the south
     * plain and the summit (z ≈ -5567) is north, so this puts the mountain at the top,
     * like every map of this level people have ever seen.
     */
    private static double sy(double worldZ) {
        return (worldZ - BobMap.WORLD_MIN) * mapScale();
    }

    private static double worldXAt(double px) {
        return BobMap.WORLD_MIN + px / mapScale();
    }

    private static double worldZAt(double py) {
        return BobMap.WORLD_MIN + py / mapScale();
    }

    private static double clampWorld(double v) {
        return Math.max(BobMap.WORLD_MIN, Math.min(BobMap.WORLD_MAX, v));
    }

    // ── Canvas input ──────────────────────────────────────────
    /**
     * Enrutado del plano. El {@code if (editingEnemies())} es lo único que decide de
     * quién es el evento, y lee {@link #focus}: ni el press ni el drag miran el estado
     * de los ToggleButton, que es lo que hacía que un arrastre pudiera cruzar de capa.
     */
    private void onMapPressed(MouseEvent e) {
        if (editingEnemies()) {
            draggingFixedRow = -1;      // la capa de Mario no tiene nada abierto
            onEnemyPressed(e);
            return;
        }
        draggingEnemy = false;          // ni la de enemigos
        onMarioPressed(e);
    }

    private void onMapDragged(MouseEvent e) {
        if (editingEnemies()) {
            onEnemyDragged(e);
            return;
        }
        onMarioDragged(e);
    }

    // ── Canvas input: capa de Mario ───────────────────────────
    /**
     * Press en modo "punto fijo": si se ha pinchado encima de un disco de spawn se
     * agarra ESA fila; si no, se mueve la fila activa al punto pulsado.
     *
     * <p>Antes se escribía siempre en la fila activa, así que con varios puntos en el
     * plano pinchar sobre el disco "1" movía el "0" — el mismo "el drag mueve el
     * objeto equivocado" que ya estaba resuelto en la capa de enemigos.
     */
    private void onMarioPressed(MouseEvent e) {
        if (!SP_FIXED.equals(spawnModeName())) return;
        if (fixedRowList.isEmpty()) {
            addFixedRow(clampWorld(worldXAt(e.getX())), clampWorld(worldZAt(e.getY())), 0);
        }
        int hit = spawnRowAt(e.getX(), e.getY());
        if (hit >= 0) selectFixedRow(hit);
        draggingFixedRow = activeFixedRow();
        writeFixedRow(draggingFixedRow, e);
    }

    private void onMarioDragged(MouseEvent e) {
        if (draggingFixedRow < 0 || !SP_FIXED.equals(spawnModeName())) return;
        writeFixedRow(draggingFixedRow, e);
    }

    /** Vuelca la posición del puntero en la fila i. Cada setText ya redibuja. */
    private void writeFixedRow(int i, MouseEvent e) {
        if (i < 0 || i >= fixedRowList.size()) return;
        SpawnRow r = fixedRowList.get(i);
        r.x().setText(fmtCoord(clampWorld(worldXAt(e.getX()))));
        r.z().setText(fmtCoord(clampWorld(worldZAt(e.getY()))));
    }

    /**
     * Índice de la fila cuyo disco de spawn está bajo el puntero, o -1. El radio de
     * agarre es el del disco dibujado en {@link #drawSpawns} (7px) + 2 de margen.
     *
     * <p>Se recorre al revés porque {@code drawSpawns} agrupa los puntos repetidos en
     * el primero que encuentra: ir de atrás hacia delante devuelve la fila más
     * reciente, que es la que el usuario acaba de crear y quiere mover.
     */
    private int spawnRowAt(double px, double py) {
        for (int i = fixedRowList.size() - 1; i >= 0; i--) {
            double[] v = rowValues(fixedRowList.get(i));
            double dx = sx(v[0]) - px, dy = sy(v[1]) - py;
            if (Math.sqrt(dx * dx + dy * dy) <= 9.0) return i;
        }
        return -1;
    }

    // ── Canvas input: capa de enemigos ────────────────────────
    /**
     * Marcadores del acto actual. Es la lista que se dibuja y sobre la que se hace
     * hit-test, así que pedirla una vez por evento/redibujado mantiene plano y
     * selección hablando de lo mismo.
     */
    private List<BobMap.Marker> currentMarkers() {
        return BobMap.enemiesFor(selectedStarId());
    }

    private BobMap.Marker markerByKey(String key) {
        if (key == null) return null;
        for (BobMap.Marker m : currentMarkers()) {
            if (m.movable() && m.ovKey().equals(key)) return m;
        }
        return null;
    }

    /** Posición efectiva de un marcador: la del override si lo hay, o la original. */
    private double[] effectivePos(BobMap.Marker m) {
        if (m.movable()) {
            GameLauncher.EnemyOverride ov = activeOverrides().get(m.ovKey());
            if (ov != null) return new double[] { ov.x(), ov.z() };
        }
        return new double[] { m.x(), m.z() };
    }

    /**
     * Enemigo arrastrable más cercano al puntero, o null. Radio de agarre = el del
     * marcador + 3px con un suelo de 7: los goombas son discos de 4px y pedir
     * precisión de 4px en un plano donde 1px = 28 unidades del mundo es injugable.
     */
    private BobMap.Marker enemyAt(double px, double py) {
        BobMap.Marker best = null;
        double bestD = Double.MAX_VALUE;
        for (BobMap.Marker m : currentMarkers()) {
            if (!m.movable()) continue;
            double[] p = effectivePos(m);
            double dx = sx(p[0]) - px, dy = sy(p[1]) - py;
            double d = Math.sqrt(dx * dx + dy * dy);
            double grab = Math.max(7.0, m.kind().r + 3.0);
            if (d <= grab && d < bestD) { bestD = d; best = m; }
        }
        return best;
    }

    private void onEnemyPressed(MouseEvent e) {
        BobMap.Marker hit = enemyAt(e.getX(), e.getY());
        if (hit == null) {
            // Click en vacío = deseleccionar. NO mueve al seleccionado: un fallo de
            // puntería no debe teleportar al enemigo al otro lado del mapa.
            endMapDrag();
            selectEnemy(null);
            return;
        }
        if (e.getClickCount() >= 2) {
            endMapDrag();
            selectEnemy(hit.ovKey());
            // runLater y no showAndWait aquí mismo: selectEnemy() acaba de tocar el
            // grafo (rebuildLegend) y abrir un bucle de eventos anidado dentro del
            // handler del press con un layout pendiente es el camino corto al
            // "showAndWait is not allowed during layout processing".
            final BobMap.Marker target = hit;
            Platform.runLater(() -> openEnemyDialog(target));
            return;
        }
        draggedEnemyKey = hit.ovKey();
        draggingEnemy   = true;
        selectEnemy(hit.ovKey());
    }

    /**
     * Enemigo agarrado en el press. El arrastre NO puede leer
     * {@code selectedEnemyKey}: un {@link #rebuildEnemyRows()} a media arrastrada crea
     * TextField nuevos y, si alguno se lleva el foco, su listener cambia la selección —
     * a partir de ese momento el ratón movía a otro enemigo.
     */
    private String draggedEnemyKey;

    private void onEnemyDragged(MouseEvent e) {
        if (!draggingEnemy || draggedEnemyKey == null) return;
        BobMap.Marker m = markerByKey(draggedEnemyKey);
        if (m == null) {        // el acto cambió a media arrastrada
            endMapDrag();
            return;
        }
        double wx = clampWorld(worldXAt(e.getX()));
        double wz = clampWorld(worldZAt(e.getY()));
        Double y = keepY(m);
        boolean isNew = !activeOverrides().containsKey(m.ovKey());
        mutableOverrides().put(m.ovKey(),
            new GameLauncher.EnemyOverride(m.ovType(), m.ovIdx(), wx, y, wz));
        // Fila nueva → hay que crear el nodo; si ya existía basta con refrescar sus dos
        // campos, porque reconstruir la lista en cada píxel del arrastre destruiría los
        // TextField sesenta veces por segundo.
        if (isNew) {
            rebuildEnemyRows();
        } else {
            syncEnemyRow(m.ovKey(), wx, wz);
            redrawMap();
        }
    }

    /** Y actual del override (o null = auto): arrastrar en XZ no debe perderla. */
    private Double keepY(BobMap.Marker m) {
        GameLauncher.EnemyOverride ov = activeOverrides().get(m.ovKey());
        return ov == null ? null : ov.y();
    }

    /**
     * Edición manual de X / Y / Z. Y vacía o "auto" = auto-floor; se ofrece porque hay
     * sitios (islas, la cima) donde el find_floor del C acierta y otros (sobre agua,
     * huecos) donde el enemigo se queda quieto y hay que dar la altura a mano.
     */
    private void openEnemyDialog(BobMap.Marker m) {
        // El diálogo llega por Platform.runLater, así que entre el doble click y esta
        // línea el usuario pudo cambiar de foco, de instancia o de acto. Sin esta
        // comprobación el OK escribía el override en el conjunto equivocado.
        if (!editingEnemies() || markerByKey(m.ovKey()) == null) return;
        final int targetKey = activeEnemyKey();

        GameLauncher.EnemyOverride cur = activeOverrides().get(m.ovKey());
        double curX = cur != null ? cur.x() : m.x();
        double curZ = cur != null ? cur.z() : m.z();
        Double curY = cur != null ? cur.y() : null;

        TextField fx = coordField(curX, 80);
        TextField fz = coordField(curZ, 80);
        TextField fy = coordField(0, 80);
        fy.setText(curY == null ? "" : fmtCoord(curY));
        fy.setPromptText("auto");

        GridPane g = new GridPane();
        g.setHgap(8);
        g.setVgap(6);
        g.setPadding(new Insets(10));
        g.addRow(0, label("X", 11, TEXT2, false), fx);
        g.addRow(1, label("Y", 11, TEXT2, false), fy);
        g.addRow(2, label("Z", 11, TEXT2, false), fz);
        g.add(label("Y vacía = suelo automático", 10, TEXT2, false), 0, 3, 2, 1);

        Dialog<ButtonType> dlg = new Dialog<>();
        dlg.setTitle("Enemigo " + m.ovKey());
        dlg.setHeaderText(m.kind().label + " · idx " + m.ovIdx()
                          + "\noriginal: " + (int) m.x() + ", " + (int) m.z());
        dlg.getDialogPane().getStyleClass().add("enemy-dialog");
        dlg.getDialogPane().getStylesheets().add(cssUri());
        dlg.getDialogPane().setContent(g);
        dlg.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        if (mapCanvas != null && mapCanvas.getScene() != null) {
            dlg.initOwner(mapCanvas.getScene().getWindow());
        }

        if (dlg.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) return;
        // Se escribe en el conjunto que estaba activo al ABRIR el diálogo, no en el que
        // esté activo ahora: el diálogo es modal respecto a la ventana, pero su bucle
        // anidado sigue procesando eventos y la instancia activa pudo cambiar.
        if (activeEnemyKey() != targetKey) return;
        mutableOverrides().put(m.ovKey(), new GameLauncher.EnemyOverride(
            m.ovType(), m.ovIdx(),
            clampWorld(parseD(fx, curX)), parseY(fy), clampWorld(parseD(fz, curZ))));
        rebuildEnemyRows();
    }

    // ── Enemy flags handed to GameLauncher ────────────────────
    /**
     * Mapa listo para {@link GameLauncher.TrainingConfig}.
     *
     * <p>Con "todas" marcado se emite SOLO la clave -1 (sale como {@code --enemy},
     * común a todas las instancias); si no, solo las claves por instancia. Los dos
     * conjuntos se conservan en memoria al alternar el checkbox: mezclarlos daría
     * overrides duplicados para el mismo enemigo y el C se quedaría con el primero,
     * que es exactamente el tipo de comportamiento que nadie espera.
     */
    private java.util.Map<Integer, List<GameLauncher.EnemyOverride>> currentEnemyCfg() {
        java.util.Map<Integer, List<GameLauncher.EnemyOverride>> out = new java.util.TreeMap<>();
        boolean all = enemyAllCheck != null && enemyAllCheck.isSelected();
        for (java.util.Map.Entry<Integer, java.util.LinkedHashMap<String, GameLauncher.EnemyOverride>>
                 en : enemyOverrides.entrySet()) {
            int k = en.getKey();
            if (all != (k < 0)) continue;
            if (en.getValue().isEmpty()) continue;
            out.put(k, new ArrayList<>(en.getValue().values()));
        }
        return out;
    }

    // ── Drawing ───────────────────────────────────────────────
    private static final Font TAG_FONT   = Font.font("monospace", FontWeight.BOLD, 9);
    private static final Font INDEX_FONT = Font.font("monospace", FontWeight.BOLD, 9);

    private void redrawMap() {
        if (mapCanvas == null) return;
        GraphicsContext g = mapCanvas.getGraphicsContext2D();
        g.clearRect(0, 0, MAP_PX, MAP_PX);
        g.setFill(Color.web(MAP_BG));
        g.fillRect(0, 0, MAP_PX, MAP_PX);

        // Grid every 1000 world units; the x=0 / z=0 axes a shade brighter.
        g.setLineWidth(1);
        for (double v = BobMap.WORLD_MIN; v <= BobMap.WORLD_MAX; v += BobMap.GRID_STEP) {
            boolean axis = Math.abs(v) < 0.5;
            g.setStroke(Color.web(axis ? MAP_AXIS : BORDER));
            double p = Math.floor(sx(v)) + 0.5;
            g.strokeLine(p, 0, p, MAP_PX);
            g.strokeLine(0, p, MAP_PX, p);
        }

        List<BobMap.Marker> enemies = currentMarkers();
        for (BobMap.Marker m : enemies) drawMarker(g, m);

        drawWarp(g);
        drawSpawns(g);

        rebuildLegend(enemies);
        updateSpawnHint();
        updateEnemyHint();
    }

    /**
     * Un marcador en su posición EFECTIVA (override si lo hay). Cuando hay override se
     * pinta además un fantasma en la posición original unido por una línea: sin esa
     * referencia es imposible saber de un vistazo qué se ha tocado y cuánto.
     */
    private void drawMarker(GraphicsContext g, BobMap.Marker m) {
        double[] p = effectivePos(m);
        double cx = sx(p[0]), cy = sy(p[1]), r = m.kind().r;
        boolean moved = m.movable() && activeOverrides().containsKey(m.ovKey());
        // La selección solo se pinta en modo enemigos: su aro es ENEMY_SEL_COL, el
        // MISMO amarillo que los discos de spawn, así que un enemigo seleccionado que
        // sobrevivía al volver a modo Mario se leía como un punto de aparición.
        boolean sel   = editingEnemies() && m.movable() && m.ovKey().equals(selectedEnemyKey);

        if (moved) {
            double ox = sx(m.x()), oy = sy(m.z());
            g.setStroke(Color.web(ENEMY_GHOST_COL, 0.85));
            g.setLineWidth(1);
            g.strokeOval(ox - r, oy - r, r * 2, r * 2);
            g.setLineDashes(3, 3);
            g.strokeLine(ox, oy, cx, cy);
            g.setLineDashes((double[]) null);
        }

        g.setFill(Color.web(m.kind().hex));
        g.fillOval(cx - r, cy - r, r * 2, r * 2);
        // Thin light outline: chain chomp is almost black and would vanish otherwise.
        g.setStroke(Color.web("#000000", 0.55));
        g.setLineWidth(1);
        g.strokeOval(cx - r, cy - r, r * 2, r * 2);

        // Aro de "esto se puede agarrar", solo en modo enemigos: en modo Mario sería
        // ruido sobre un plano que ahí es de solo lectura.
        if (editingEnemies() && m.movable() && !sel) {
            g.setStroke(Color.web(ACCENT, 0.9));
            g.setLineWidth(1);
            g.strokeOval(cx - r - 2.5, cy - r - 2.5, (r + 2.5) * 2, (r + 2.5) * 2);
        }
        if (sel) {
            g.setStroke(Color.web(ENEMY_SEL_COL));
            g.setLineWidth(1.8);
            g.strokeOval(cx - r - 3, cy - r - 3, (r + 3) * 2, (r + 3) * 2);
        }

        if (m.tag() != null) {
            g.setFill(Color.WHITE);
            g.setFont(TAG_FONT);
            g.setTextAlign(TextAlignment.CENTER);
            g.fillText(m.tag(), cx, cy + 3.2);
            g.setTextAlign(TextAlignment.LEFT);
        }
    }

    /** The level's own warp, always drawn in grey as a reference point. */
    private void drawWarp(GraphicsContext g) {
        double cx = sx(BobMap.WARP_X), cy = sy(BobMap.WARP_Z);
        g.setStroke(Color.web(WARP_COL));
        g.setLineWidth(1.4);
        g.strokeLine(cx - 5, cy, cx + 5, cy);
        g.strokeLine(cx, cy - 5, cx, cy + 5);
        g.strokeOval(cx - 4, cy - 4, 8, 8);
    }

    /**
     * One yellow disc per spawn point with the instance indices inside. Instances that
     * share a point (round-robin with fewer points than instances) are merged into a
     * single "0,2" label instead of stacking unreadable circles on the same pixel.
     */
    private void drawSpawns(GraphicsContext g) {
        List<double[]> pts = spawnPoints();
        if (pts.isEmpty()) return;

        List<double[]> uniq = new ArrayList<>();      // {x, z, yaw}
        List<StringBuilder> labels = new ArrayList<>();
        for (int i = 0; i < pts.size(); i++) {
            double[] p = pts.get(i);
            int hit = -1;
            for (int k = 0; k < uniq.size(); k++) {
                if (Math.abs(uniq.get(k)[0] - p[0]) < 1 && Math.abs(uniq.get(k)[1] - p[1]) < 1) {
                    hit = k;
                    break;
                }
            }
            if (hit < 0) {
                uniq.add(p);
                labels.add(new StringBuilder(String.valueOf(i)));
            } else {
                labels.get(hit).append(',').append(i);
            }
        }

        for (int k = 0; k < uniq.size(); k++) {
            double[] p = uniq.get(k);
            double cx = sx(p[0]), cy = sy(p[1]);
            // Yaw tick: SM64 forward is (sin yaw, cos yaw) over (x, z), and +Z is down
            // on this canvas, so the screen vector is (sin, cos) with no sign flip.
            double rad = Math.toRadians(p[2]);
            g.setStroke(Color.web(SPAWN_COL));
            g.setLineWidth(1.6);
            g.strokeLine(cx, cy, cx + Math.sin(rad) * 13, cy + Math.cos(rad) * 13);

            double r = 7;
            g.setFill(Color.web(SPAWN_COL));
            g.fillOval(cx - r, cy - r, r * 2, r * 2);
            g.setStroke(Color.web("#1A1A00"));
            g.setLineWidth(1);
            g.strokeOval(cx - r, cy - r, r * 2, r * 2);

            g.setFill(Color.web("#201A00"));
            g.setFont(INDEX_FONT);
            g.setTextAlign(TextAlignment.CENTER);
            g.fillText(labels.get(k).toString(), cx, cy + 3.2);
            g.setTextAlign(TextAlignment.LEFT);
        }
    }

    /** Legend limited to the kinds actually on screen for this act, 2 columns. */
    private void rebuildLegend(List<BobMap.Marker> enemies) {
        if (legendBox == null) return;
        legendBox.getChildren().clear();
        int i = 0;
        for (BobMap.Kind k : BobMap.Kind.values()) {
            boolean present = false;
            for (BobMap.Marker m : enemies) {
                if (m.kind() == k) { present = true; break; }
            }
            if (!present) continue;
            legendBox.add(legendItem(k.hex, k.label), i % 2, i / 2);
            i++;
        }
        legendBox.add(legendItem(WARP_COL, "warp nivel"), i % 2, i / 2);
        i++;
        legendBox.add(legendItem(SPAWN_COL, "spawn (nº inst)"), i % 2, i / 2);
        if (editingEnemies()) {
            i++;
            legendBox.add(legendItem(ENEMY_GHOST_COL, "posición original"), i % 2, i / 2);
        }
    }

    private HBox legendItem(String hex, String text) {
        Circle dot = new Circle(3.5, Color.web(hex));
        HBox h = new HBox(5, dot, label(text, 10, TEXT2, false));
        h.setAlignment(Pos.CENTER_LEFT);
        return h;
    }

    private void updateSpawnHint() {
        if (spawnHint == null) return;
        int n = instanceCount();
        String m = spawnModeName();
        if (SP_FIXED.equals(m)) {
            int k = fixedRowList.size();
            spawnHint.setText("fixed: " + k + (k == 1 ? " punto" : " puntos") + " → " + n
                              + (n == 1 ? " instancia" : " instancias")
                              + (k < n ? " (round-robin)" : ""));
        } else {
            spawnHint.setText("sin --spawn-mode: warp del nivel en las " + n + " instancias");
        }
    }

    /**
     * Cuántos overrides lleva el conjunto activo y si pasa del tope del binario.
     * El runner recorta al 32 y avisa, pero enterarse en la UI antes de lanzar es
     * bastante mejor que leerlo en la terminal cuando ya está entrenando.
     */
    private void updateEnemyHint() {
        if (enemyHint == null) return;
        int k = activeOverrides().size();
        String target = (enemyAllCheck != null && enemyAllCheck.isSelected())
            ? "--enemy (todas)"
            : "--enemy-set " + activeEnemyKey();
        enemyHint.setText(k > ENEMY_MAX
            ? target + ": " + k + " overrides → el runner recorta a " + ENEMY_MAX
            : target + ": " + k + (k == 1 ? " override" : " overrides"));
    }

    // ── Spawn flags handed to GameLauncher ────────────────────
    private record SpawnCfg(GameLauncher.SpawnMode mode, List<double[]> spawns) {}

    /**
     * Translates the UI into runner flags.
     *
     * <p>Solo hay dos salidas posibles, las mismas dos que acepta {@code --spawn-mode}:
     * DEFAULT (no se emite nada y el juego usa su warp) y FIXED con la tabla de puntos
     * que el runner reparte round-robin entre las instancias.
     */
    private SpawnCfg currentSpawnCfg() {
        if (!SP_FIXED.equals(spawnModeName())) {
            return new SpawnCfg(GameLauncher.SpawnMode.DEFAULT, List.of());
        }
        List<double[]> out = new ArrayList<>();
        for (double[] r : fixedValues()) {
            out.add(new double[] { r[0], Double.NaN, r[1], r[2] });  // NaN = auto-floor
        }
        return new SpawnCfg(GameLauncher.SpawnMode.FIXED, out);
    }

    // ── Small styled controls used by the spawn panels ────────
    private Label colHeader(String text, double w) {
        Label l = label(text, 10, TEXT2, false);
        l.setMinWidth(w);
        l.setMaxWidth(w);
        return l;
    }

    private TextField coordField(double value, double w) {
        TextField f = new TextField(fmtCoord(value));
        f.getStyleClass().add("coord");
        f.setPrefWidth(w);
        f.setMinWidth(w);
        f.setMaxWidth(w);
        return f;
    }

    private Button miniButton(String text) {
        Button b = new Button(text);
        b.setStyle(miniStyle(false));
        b.setOnMouseEntered(e -> b.setStyle(miniStyle(true)));
        b.setOnMouseExited(e  -> b.setStyle(miniStyle(false)));
        return b;
    }

    private String miniStyle(boolean hover) {
        return "-fx-background-color:" + (hover ? SURF_H : SURFACE) + ";" +
               "-fx-text-fill:" + (hover ? TEXT1 : TEXT2) + ";" +
               "-fx-font-family:monospace; -fx-font-size:10px;" +
               "-fx-border-color:" + BORDER + "; -fx-border-width:1;" +
               "-fx-background-radius:4; -fx-border-radius:4;" +
               "-fx-cursor:hand; -fx-padding:2 7 2 7;" +
               "-fx-focus-color:transparent; -fx-faint-focus-color:transparent;";
    }

    /** Integers print without ".0": the CLI takes both, but humans read these. */
    private static String fmtCoord(double v) {
        if (v == Math.rint(v)) return String.valueOf((long) v);
        return String.format(java.util.Locale.ROOT, "%.1f", v);
    }

    // ── Speed control (spinner, 1×–100×) ───────────────────────
    // Range mirrors the --speed clamp in src/pc/pc_main.c (1.0–100.0). --speed is a
    // sleep-based frame limiter (src/pc/gfx/gfx_dummy.c): asking for more than the CPU
    // can deliver never breaks anything, the instance just runs slower than requested.
    private static final int RL_SPEED_MIN = 1;
    private static final int RL_SPEED_MAX = 100;
    private static final int RL_SPEED_DEF = 5;
    /** Nominal game tick rate the limiter budgets against (1/(30×speed) per frame). */
    private static final int BASE_FPS     = 30;

    private VBox buildRlSpeedBox() {
        Label lbl = label("Game speed", 12, TEXT2, false);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        rlSpeedSpinner = new Spinner<>(
            new SpinnerValueFactory.IntegerSpinnerValueFactory(
                RL_SPEED_MIN, RL_SPEED_MAX, RL_SPEED_DEF));
        rlSpeedSpinner.setEditable(true);
        rlSpeedSpinner.setPrefWidth(80);
        rlSpeedSpinner.setMinWidth(80);
        rlSpeedSpinner.setMaxWidth(80);
        rlSpeedSpinner.setAccessibleText("Multiplicador de velocidad del juego para RL, de 1 a 100");
        // Commit manually typed text when the editor loses focus (same as instancesSpinner)
        rlSpeedSpinner.focusedProperty().addListener((obs, was, is) -> {
            if (!is) rlSpeedSpinner.increment(0);
        });
        rlSpeedSpinner.valueProperty().addListener((obs, o, n) -> updateLoadTexts());

        Label mult = label("×", 13, ACCENT, true);
        HBox top = new HBox(12, lbl, spacer, rlSpeedSpinner, mult);
        top.setAlignment(Pos.CENTER_LEFT);

        loadHint = label("", 11, TEXT2, false);
        HBox hintRow = new HBox(loadHint);
        hintRow.setAlignment(Pos.CENTER_RIGHT);
        VBox.setMargin(hintRow, new Insets(6, 0, 0, 0));

        Label note = label("objetivo, no garantía: si la CPU no da, baja sola", 11, TEXT2, false);
        HBox noteRow = new HBox(note);
        noteRow.setAlignment(Pos.CENTER_RIGHT);
        VBox.setMargin(noteRow, new Insets(2, 0, 0, 0));

        VBox box = new VBox(top, hintRow, noteRow);
        box.setStyle("-fx-background-color:transparent;");
        return box;
    }

    /** Speed multiplier used by the RL routes; always inside the C-side clamp. */
    private int rlSpeed() {
        if (rlSpeedSpinner == null) return RL_SPEED_DEF;
        Integer v = rlSpeedSpinner.getValue();
        if (v == null) return RL_SPEED_DEF;
        return Math.max(RL_SPEED_MIN, Math.min(RL_SPEED_MAX, v));
    }

    /**
     * Aggregate frame target across every instance. It is only a target: --speed is a
     * sleep-based limiter, so when the CPU cannot keep up each instance simply runs
     * slower on its own. Per-instance cost depends on the machine, so no "max
     * recommended speed" is invented here.
     */
    private void updateLoadTexts() {
        if (loadHint == null) return;
        int inst = instanceCount();
        int spd  = rlSpeed();
        loadHint.setText(inst + " inst × " + spd + "× → ~" + (inst * spd * BASE_FPS) + " fps objetivo");
    }

    // ── Instances section ──────────────────────────────────────
    /**
     * Ceiling on parallel instances: cores-1, not cores. The Python runner process (and
     * the OS) needs a core of its own; filling every core with game instances starves
     * the very process that drives them. Math.max(1, ...) keeps the spinner usable on
     * 1–2 core hosts, where cores-1 would be 0 or 1 and a max of 0 is a broken control.
     */
    private static int maxParallelInstances() {
        return Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
    }

    private VBox buildInstancesSection() {
        Label lbl = label("Lanzamientos", 12, TEXT2, false);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        instancesSpinner = new Spinner<>(
            new SpinnerValueFactory.IntegerSpinnerValueFactory(1, maxParallelInstances(), 1));
        instancesSpinner.setEditable(true);
        instancesSpinner.setPrefWidth(80);
        instancesSpinner.setMinWidth(80);
        instancesSpinner.setMaxWidth(80);
        instancesSpinner.setAccessibleText("Number of parallel game instances to launch");
        // Commit manually typed text when the editor loses focus
        instancesSpinner.focusedProperty().addListener((obs, was, is) -> {
            if (!is) instancesSpinner.increment(0);
        });
        instancesSpinner.valueProperty().addListener(
            (obs, o, n) -> updateInstanceTexts(n == null ? 1 : n));

        HBox top = new HBox(12, lbl, spacer, instancesSpinner);
        top.setAlignment(Pos.CENTER_LEFT);

        instancesHint = label("", 11, TEXT2, false);
        HBox hintRow = new HBox(instancesHint);
        hintRow.setAlignment(Pos.CENTER_RIGHT);
        VBox.setMargin(hintRow, new Insets(5, 0, 0, 0));

        VBox box = new VBox(top, hintRow);
        box.setStyle("-fx-background-color:transparent;");
        updateInstanceTexts(instanceCount());   // one single formatter for the hint text
        return box;
    }

    private int instanceCount() {
        if (instancesSpinner == null) return 1;
        Integer v = instancesSpinner.getValue();
        return v == null ? 1 : Math.max(1, v);
    }

    /**
     * Upper bound read from the spinner's own value factory, so the hint can never drift
     * away from what the spinner actually accepts (it used to recompute the expression
     * and showed "máx. 12" on a host where the spinner stopped at 6).
     */
    private int maxInstances() {
        if (instancesSpinner != null
                && instancesSpinner.getValueFactory()
                   instanceof SpinnerValueFactory.IntegerSpinnerValueFactory f) {
            return f.getMax();
        }
        return 1;
    }

    private void updateInstanceTexts(int n) {
        if (instancesHint != null) {
            String suffix = "  (máx. " + maxInstances() + ")";
            instancesHint.setText(n == 1 ? "1 instancia" + suffix : n + " instancias en paralelo" + suffix);
        }
        if (launchHint != null) {
            launchHint.setText(n == 1 ? "Ready to launch." : "Launching " + n + " instances.");
        }
        updateLoadTexts();
        // The map draws one marker per instance, so the instance count is an input to it.
        // El rebuild va DESPUÉS y a mano: refreshEnemyInstances() silencia el listener
        // del combo, así que al bajar el número de instancias (4 → 2 editando la 3) la
        // selección se movía a la 1 y la tabla seguía mostrando los overrides de la 3.
        refreshEnemyInstances();
        if (editingEnemies()) endMapDrag();
        rebuildEnemyRows();
    }

    // ── Launch row ─────────────────────────────────────────────
    private HBox buildLaunchRow(Stage stage) {
        Label hint = label("Ready to launch.", 12, TEXT2, false);
        launchHint = hint;

        // Semantics (kept as-is): selected == NO render, so --render is passed to the
        // runner only when the toggle is NOT selected.
        renderToggle = new ToggleButton("⬜ Render");
        renderToggle.setSelected(false);
        renderToggle.setStyle(renderToggleStyle(false));
        renderToggle.setAccessibleText("Activar o desactivar el renderizado del juego");
        renderToggle.selectedProperty().addListener((obs, o, n) -> {
            renderToggle.setText(n ? "⬛ Sin render" : "⬜ Render");
            renderToggle.setStyle(renderToggleStyle(n));
        });

        muteMusicCheck = new CheckBox("Silenciar música");
        muteMusicCheck.getStyleClass().add("spawn-check");
        muteMusicCheck.setAccessibleText("Silencia la música del juego (los efectos de sonido se mantienen)");
        muteMusicCheck.setSelected(false);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Button btn = new Button("Launch");
        btn.setStyle(launchStyle(ACCENT));
        btn.setOnMouseEntered(e -> btn.setStyle(launchStyle(ACCENT2)));
        btn.setOnMouseExited(e  -> btn.setStyle(launchStyle(ACCENT)));
        btn.setOnAction(e -> {
            int idx    = levelCombo.getSelectionModel().getSelectedIndex();
            if (idx < 0 || idx >= LEVELS.length) idx = 0;
            int starId = selectedStarId();
            int    n   = instanceCount();
            String mode = modeCombo.getSelectionModel().getSelectedItem();
            revealTerminal(stage);

            // Only route left: Java owns ONE python process; python owns the N instances.
            // renderToggle selected == "sin render", so --render goes when NOT selected.
            boolean render = renderToggle == null || !renderToggle.isSelected();
            boolean noMusic = muteMusicCheck != null && muteMusicCheck.isSelected();
            SpawnCfg sp = currentSpawnCfg();
            runTraining(new GameLauncher.TrainingConfig(
                GameLauncher.DEFAULT_ENV_ID,
                LEVELS[idx].courseId,
                starId,
                rlSpeed(),
                n,
                render,
                MODE_EVAL.equals(mode) ? "eval" : "train",
                RL_EPISODES,
                RL_MAX_STEPS,
                RL_ALGO_ARG,
                "rl_" + System.currentTimeMillis(),
                sp.mode(),
                sp.spawns(),
                noMusic,
                currentEnemyCfg()
            ));
        });

        HBox row = new HBox(12, hint, renderToggle, muteMusicCheck, spacer, btn);
        row.setAlignment(Pos.CENTER_LEFT);
        updateInstanceTexts(instanceCount());
        return row;
    }

    // ── Terminal pane ──────────────────────────────────────────
    /**
     * Graceful shutdown: SIGTERM to the whole tree (python + its game children) so
     * every process runs its cleanup handler and no shm/semaphore is leaked in the
     * kernel; only SIGKILL as a last resort. Runs off the FX thread (waits up to 4s).
     */
    private void stopAllProcesses() {
        java.util.List<Process> snapshot;
        synchronized (activeProcesses) {
            snapshot = new java.util.ArrayList<>(activeProcesses);
            activeProcesses.clear();
        }
        if (snapshot.isEmpty()) {
            termAppend("[no active instances]");
            return;
        }
        termAppend("[stopping…]");

        Thread killer = new Thread(() -> {
            terminateTree(snapshot);
            Platform.runLater(() -> {
                termAppend("[stopped all instances]");
                setLaunchHint("stopped");
            });
        });
        killer.setDaemon(true);
        killer.start();
    }

    /** Blocking; never call from the JavaFX thread. */
    private static void terminateTree(java.util.List<Process> procs) {
        for (Process p : procs) {
            p.descendants().forEach(ProcessHandle::destroy);
            p.destroy();
        }
        for (Process p : procs) {
            try {
                if (!p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)) {
                    p.descendants().forEach(ProcessHandle::destroyForcibly);
                    p.destroyForcibly();
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
        }
    }

    /** Window close / "×": never leave orphan game instances behind. */
    private void shutdownAndExit() {
        java.util.List<Process> snapshot;
        synchronized (activeProcesses) {
            snapshot = new java.util.ArrayList<>(activeProcesses);
            activeProcesses.clear();
        }
        if (snapshot.isEmpty()) {
            Platform.exit();
            return;
        }
        termAppend("[stopping…]");
        Thread killer = new Thread(() -> {
            terminateTree(snapshot);
            Platform.runLater(Platform::exit);
        });
        killer.setDaemon(true);
        killer.start();
    }

    private VBox buildTerminalPane() {
        HBox header = new HBox();
        header.setPadding(new Insets(7, 14, 7, 14));
        header.setStyle("-fx-background-color:" + BORDER + ";");
        Label title = label("console output", 11, TEXT2, false);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Button stopBtn = new Button("Stop all");
        stopBtn.setStyle(
            "-fx-background-color:transparent; -fx-border-color:" + BORDER + ";" +
            "-fx-text-fill:" + TEXT2 + "; -fx-font-family:monospace; -fx-font-size:11px;" +
            "-fx-cursor:hand; -fx-padding:2 8 2 8; -fx-background-radius:4; -fx-border-radius:4;");
        stopBtn.setOnMouseEntered(e -> stopBtn.setStyle(
            "-fx-background-color:transparent; -fx-border-color:" + ACCENT + ";" +
            "-fx-text-fill:" + TEXT1 + "; -fx-font-family:monospace; -fx-font-size:11px;" +
            "-fx-cursor:hand; -fx-padding:2 8 2 8; -fx-background-radius:4; -fx-border-radius:4;"));
        stopBtn.setOnMouseExited(e -> stopBtn.setStyle(
            "-fx-background-color:transparent; -fx-border-color:" + BORDER + ";" +
            "-fx-text-fill:" + TEXT2 + "; -fx-font-family:monospace; -fx-font-size:11px;" +
            "-fx-cursor:hand; -fx-padding:2 8 2 8; -fx-background-radius:4; -fx-border-radius:4;"));
        stopBtn.setOnAction(e -> stopAllProcesses());

        header.getChildren().addAll(title, spacer, stopBtn);

        terminal = new TextArea();
        terminal.getStyleClass().add("term");
        terminal.setEditable(false);
        terminal.setWrapText(false);
        terminal.setPrefHeight(TERM_H - 30);
        terminal.setFocusTraversable(false);

        terminalPane = new VBox(header, terminal);
        terminalPane.setVisible(false);
        terminalPane.setManaged(false);
        return terminalPane;
    }

    private void revealTerminal(Stage stage) {
        terminalPane.setVisible(true);
        terminalPane.setManaged(true);
        int newH = BASE_H + TERM_H;
        windowClip.setHeight(newH);
        stage.setHeight(newH);
    }

    // ── RL launch (single python process owns the N instances) ──
    private void runTraining(GameLauncher.TrainingConfig cfg) {
        java.util.List<String> args = GameLauncher.buildTrainingCommand(cfg);
        termAppend("$ " + String.join(" ", args));

        java.io.File binary = GameLauncher.findBinary();
        if (binary == null || !binary.exists()) {
            // Python spawns the game, but failing here gives an immediate, clear error.
            termAppend("[error] binary not found — run: make VERSION=us");
            return;
        }
        if (!binary.canExecute()) binary.setExecutable(true);

        java.io.File root = GameLauncher.projectRoot();
        if (root == null || !root.isDirectory()) {
            termAppend("[error] project root not found");
            return;
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(args);
            pb.directory(root);                                 // so `-m gymnasium_env.runner` resolves
            pb.environment().put("PYTHONUNBUFFERED", "1");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            synchronized (activeProcesses) { activeProcesses.add(p); }
            setLaunchHint(cfg.mode().equals("eval") ? "evaluating…" : "training…");

            Thread reader = new Thread(() -> {
                try (var br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        final String ln = line;
                        Platform.runLater(() -> termAppendEvent(ln));
                    }
                    int code = p.waitFor();
                    synchronized (activeProcesses) { activeProcesses.remove(p); }
                    Platform.runLater(() -> termAppend("[exited with code " + code + "]"));
                } catch (Exception e) {
                    synchronized (activeProcesses) { activeProcesses.remove(p); }
                    Platform.runLater(() -> termAppend("[error] " + e.getMessage()));
                }
            });
            reader.setDaemon(true);
            reader.start();

        } catch (Exception e) {
            termAppend("[error] " + e.getMessage());
        }
    }

    // ── Runner event lines: "@@{...json...}" ───────────────────
    // Deliberately NOT a JSON parser: just enough regex to read "ev" / "i" and
    // print the payload without the "@@" marker.
    private static final java.util.regex.Pattern EV_PAT =
        java.util.regex.Pattern.compile("\"ev\"\\s*:\\s*\"([^\"]*)\"");
    private static final java.util.regex.Pattern IDX_PAT =
        java.util.regex.Pattern.compile("\"i\"\\s*:\\s*(\\d+)");
    private static final java.util.regex.Pattern EPISODES_PAT =
        java.util.regex.Pattern.compile("\"episodes\"\\s*:\\s*(\\d+)");

    private void termAppendEvent(String raw) {
        if (raw == null) return;
        if (!raw.startsWith("@@")) { termAppend(raw); return; }

        String payload = raw.substring(2).trim();
        java.util.regex.Matcher m = EV_PAT.matcher(payload);
        String ev = m.find() ? m.group(1) : "event";

        // Pretty-print: drop braces/quotes and the redundant "ev" pair, keep key=value pairs.
        String body = payload;
        if (body.startsWith("{") && body.endsWith("}")) body = body.substring(1, body.length() - 1);
        body = EV_PAT.matcher(body).replaceFirst("");
        body = body.replace("\"", "").replace(":", "=").replace(",", " ").trim();
        termAppend("[" + ev + "]" + (body.isEmpty() ? "" : " " + body));

        switch (ev) {
            case "start"         -> setLaunchHint("starting…");
            case "ready"         -> setLaunchHint("ready");
            case "instance_done" -> setLaunchHint("instance done");
            case "episode" -> {
                java.util.regex.Matcher mi = IDX_PAT.matcher(payload);
                setLaunchHint(mi.find()
                    ? "episode " + mi.group(1) + "/" + RL_EPISODES
                    : "training…");
            }
            case "done"    -> {
                java.util.regex.Matcher me = EPISODES_PAT.matcher(payload);
                setLaunchHint(me.find() ? "done (" + me.group(1) + " episodes)" : "done");
            }
            case "error"   -> setLaunchHint("error");
            default        -> { /* unknown event: already printed above */ }
        }
    }

    private void setLaunchHint(String text) {
        if (launchHint != null) launchHint.setText(text);
    }

    private void termAppend(String line) {
        terminal.appendText(line + "\n");
    }

    // ── Helpers ────────────────────────────────────────────────
    private Label label(String text, int size, String color, boolean bold) {
        Label l = new Label(text);
        l.setStyle(labelStyle(size, color, bold));
        return l;
    }

    /**
     * El estilo inline de un label, aparte para poder recolorearlo después. Un
     * setTextFill() no serviría: el estilo inline gana a los valores puestos por
     * código, así que recolorear exige volver a escribir la cadena completa.
     */
    private static String labelStyle(int size, String color, boolean bold) {
        return "-fx-font-family:monospace; -fx-font-size:" + size + "px;" +
               " -fx-text-fill:" + color + ";" +
               (bold ? " -fx-font-weight:bold;" : "");
    }

    private Separator divider() {
        Separator s = new Separator();
        s.setStyle("-fx-background-color:" + BORDER + "; -fx-pref-height:1px; -fx-border-color:transparent;");
        return s;
    }

    private String closeStyle(String color) {
        return "-fx-font-family:monospace; -fx-font-size:16px; -fx-text-fill:" + color + ";" +
               "-fx-background-color:transparent; -fx-border-color:transparent;" +
               "-fx-cursor:hand; -fx-padding:0 4 2 4;";
    }

    private String renderToggleStyle(boolean selected) {
        return "-fx-background-color:" + (selected ? SURF_H : SURFACE) + ";" +
               "-fx-text-fill:" + (selected ? TEXT1 : TEXT2) + ";" +
               "-fx-font-family:monospace; -fx-font-size:12px;" +
               "-fx-border-color:" + BORDER + "; -fx-border-width:1;" +
               "-fx-background-radius:6; -fx-border-radius:6;" +
               "-fx-cursor:hand; -fx-padding:5 12 5 12;" +
               "-fx-focus-color:transparent; -fx-faint-focus-color:transparent;";
    }

    private String launchStyle(String bg) {
        return "-fx-background-color:" + bg + "; -fx-text-fill:white;" +
               "-fx-font-family:monospace; -fx-font-size:13px; -fx-font-weight:bold;" +
               "-fx-background-radius:8; -fx-cursor:hand; -fx-padding:8 20 8 20;";
    }

    // ══════════════════════════════════════════════════════════
    public static void main(String[] args) { launch(args); }

    record Star(String name, int id) {}
    record Level(String name, String course, String courseId, Star[] stars) {}
}
