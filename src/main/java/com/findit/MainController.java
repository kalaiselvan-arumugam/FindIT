package com.findit;

import com.findit.engine.*;
import com.findit.model.FileEntry;
import com.findit.persistence.IndexStore;
import com.findit.ui.AppTheme;
import com.findit.ui.SettingsController;
import com.findit.util.GlobalHotkeyManager;
import com.findit.util.Settings;
import javafx.application.Platform;
import javafx.animation.Animation;
import javafx.animation.Interpolator;
import javafx.animation.PauseTransition;
import javafx.animation.RotateTransition;
import javafx.beans.binding.Bindings;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.SortedList;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.util.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.Icon;
import javax.swing.filechooser.FileSystemView;
import java.awt.Desktop;
import java.awt.image.BufferedImage;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * FXML controller for the main Find IT window.
 * Wires the UI to the engine layer; no business logic lives here.
 */
public class MainController {

    private static final Logger LOG = LoggerFactory.getLogger(MainController.class);

    // ── FXML injected ────────────────────────────────────────────────────────
    @FXML private TextField searchField;
    @FXML private Button clearBtn;
    @FXML private ToggleButton matchCaseBtn;
    @FXML private ToggleButton wholeWordBtn;
    @FXML private ToggleButton matchPathBtn;
    @FXML private ToggleButton regexBtn;
    @FXML private Button reindexBtn;
    @FXML private Button settingsBtn;
    // Frameless title bar
    @FXML private javafx.scene.layout.HBox titleBar;
    @FXML private Button minimizeBtn;
    @FXML private Button maximizeBtn;
    @FXML private Button closeBtn;
    @FXML private javafx.scene.layout.HBox indexingSpinner;
    @FXML private TableView<FileEntry> resultTable;
    @FXML private TableColumn<FileEntry, String> nameCol;
    @FXML private TableColumn<FileEntry, String> pathCol;
    @FXML private TableColumn<FileEntry, Long>   sizeCol;
    @FXML private TableColumn<FileEntry, Long>   dateCol;
    @FXML private Label indexCountLabel;
    @FXML private Label resultCountLabel;
    @FXML private Label stateLabel;
    @FXML private Label placeholderTitle;
    @FXML private Label placeholderHint;
    @FXML private Label spinnerGlyph;

    // ── Engine refs ───────────────────────────────────────────────────────────
    private FileIndexer fileIndexer;
    private SearchEngine searchEngine;
    private IndexStore indexStore;
    private GlobalHotkeyManager hotkeyManager;

    /**
     * LRU icon cache capped at 200 entries.
     * The original ConcurrentHashMap had no eviction — with hundreds of unique
     * file extensions it grew without bound. JavaFX Image objects hold decoded
     * pixel data; uncapped, this cache can reach 50-200 MB.
     * 200 entries comfortably covers all common extension types.
     */
    private static final Map<String, Image> ICON_CACHE =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<String, Image>(256, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(java.util.Map.Entry<String, Image> eldest) {
                            return size() > 200;
                        }
                    }
            );
    private static final java.util.Set<String> ICON_LOADING = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Extensions the shell has no icon for — stops the lookup being retried on every scroll. */
    private static final java.util.Set<String> ICON_MISSES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Height of one results row. base.css sets the cell padding and the row font;
     * the cell needs that padding plus one line of text, so 30 leaves slack.
     * UiLayoutTest measures the real cells and fails if a bigger padding no
     * longer fits, or if this height grows far past what the text needs.
     */
    static final double RESULTS_ROW_HEIGHT = 30;

    private static final String PLACEHOLDER_TITLE = "Type to search files and folders";
    private static final String PLACEHOLDER_HINT = "Tip: ext:pdf,docx   size:>10mb   path:D:/docs";

    // ── Other refs ────────────────────────────────────────────────────────────
    private Stage primaryStage;
    private Scene scene;
    private RotateTransition spinnerRotation;
    // Title bar drag support
    private double dragOffsetX, dragOffsetY;

    // ── Table data ────────────────────────────────────────────────────────────
    private final ObservableList<FileEntry> results = FXCollections.observableArrayList();
    private PauseTransition debounce;

    // ── Dependency injection (called from Main.java) ──────────────────────────
    public void init(Stage stage, Scene scene,
                     FileIndexer fileIndexer, SearchEngine searchEngine,
                     IndexStore indexStore, GlobalHotkeyManager hotkeyManager) {
        this.primaryStage = stage;
        this.scene = scene;
        this.fileIndexer = fileIndexer;
        this.searchEngine = searchEngine;
        this.indexStore   = indexStore;
        this.hotkeyManager = hotkeyManager;
        bindTitleBarState();
        wireEngine();
    }

    @FXML
    private void initialize() {
        setupTable();
        setupSearchBar();
        setupContextMenu();
        setupKeyboardShortcuts();
        setupTitleBar();
    }

    // ── Frameless Title Bar ───────────────────────────────────────────────────

    private void setupTitleBar() {
        if (titleBar == null) return;

        // Drag to move
        titleBar.setOnMousePressed(e -> {
            if (primaryStage != null) {
                dragOffsetX = e.getScreenX() - primaryStage.getX();
                dragOffsetY = e.getScreenY() - primaryStage.getY();
            }
        });
        titleBar.setOnMouseDragged(e -> {
            if (primaryStage != null) {
                // Restore if maximised before dragging
                if (primaryStage.isMaximized()) {
                    primaryStage.setMaximized(false);
                    dragOffsetX = primaryStage.getWidth() / 2;
                    dragOffsetY = 18;
                }
                primaryStage.setX(e.getScreenX() - dragOffsetX);
                primaryStage.setY(e.getScreenY() - dragOffsetY);
            }
        });
        // Double-click title bar to maximise/restore
        titleBar.setOnMouseClicked(e -> {
            if (e.getClickCount() == 2 && primaryStage != null)
                primaryStage.setMaximized(!primaryStage.isMaximized());
        });

        // Window buttons (wired after primaryStage is set in init())
        if (minimizeBtn != null) minimizeBtn.setOnAction(e -> { if (primaryStage != null) primaryStage.setIconified(true); });
        if (maximizeBtn != null) maximizeBtn.setOnAction(e -> { if (primaryStage != null) primaryStage.setMaximized(!primaryStage.isMaximized()); });
        if (closeBtn   != null) closeBtn.setOnAction(e -> {
            if (primaryStage != null) primaryStage.fireEvent(
                new javafx.stage.WindowEvent(primaryStage, javafx.stage.WindowEvent.WINDOW_CLOSE_REQUEST)
            );
        });
    }

    // ── Table Setup ───────────────────────────────────────────────────────────

    private void setupTable() {
        nameCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(c.getValue().name()));
        pathCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(c.getValue().path()));
        sizeCol.setCellValueFactory(c -> new javafx.beans.property.SimpleLongProperty(c.getValue().size()).asObject());
        dateCol.setCellValueFactory(c -> new javafx.beans.property.SimpleLongProperty(c.getValue().lastModified()).asObject());

        // Custom cell renderers
        nameCol.setCellFactory(col -> new TableCell<>() {
            private final ImageView imageView = new ImageView();
            {
                imageView.setFitHeight(16);
                imageView.setFitWidth(16);
            }
            @Override protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setText(null);
                    setGraphic(null);
                    applyDirClass(this, false);
                    return;
                }
                int idx = getIndex();
                if (idx < 0 || getTableView() == null || idx >= getTableView().getItems().size()) {
                    setGraphic(null);
                    setText(null);
                    return;
                }

                FileEntry e = getTableView().getItems().get(idx);
                setText(item);
                applyDirClass(this, e.isDirectory());

                if (!com.findit.util.Settings.get().showIcons()) {
                    setGraphic(null);
                    return;
                }

                String ext = getExtension(e.name());
                String key = e.isDirectory() ? ":DIR:" : ext;
                if (ICON_MISSES.contains(key)) {
                    setGraphic(null);
                    return;
                }
                Image cached = ICON_CACHE.get(key);

                if (cached != null) {
                    imageView.setImage(cached);
                    setGraphic(imageView);
                } else {
                    setGraphic(null);
                    if (ICON_LOADING.add(key)) { // Only one Task per extension at a time
                        java.util.concurrent.CompletableFuture.supplyAsync(() -> getSystemIconFor(e))
                            .thenAccept(icon -> {
                                ICON_LOADING.remove(key);
                                javafx.application.Platform.runLater(() -> {
                                    int currentIdx = getIndex();
                                    if (icon == null) {
                                        ICON_MISSES.add(key);
                                        return;
                                    }
                                    if (getTableView() != null && currentIdx >= 0 && currentIdx < getTableView().getItems().size()
                                            && getTableView().getItems().get(currentIdx) == e) {
                                        imageView.setImage(icon);
                                        setGraphic(imageView);
                                    }
                                });
                            });
                    }
                }

            }
        });

        pathCol.setCellFactory(col -> {
            TableCell<FileEntry, String> cell = new TableCell<>() {
                @Override protected void updateItem(String item, boolean empty) {
                    super.updateItem(item, empty);
                    setText(empty || item == null ? null : item);
                }
            };
            cell.getStyleClass().add("path-cell");
            return cell;
        });

        sizeCol.setCellFactory(col -> {
            TableCell<FileEntry, Long> cell = new TableCell<>() {
                @Override protected void updateItem(Long item, boolean empty) {
                    super.updateItem(item, empty);
                    if (empty || item == null) { setText(null); return; }
                    int idx = getIndex();
                    if (idx < 0 || getTableView() == null || idx >= getTableView().getItems().size()) { setText(null); return; }
                    FileEntry e = getTableView().getItems().get(idx);
                    setText(e.formattedSize());
                }
            };
            cell.getStyleClass().add("size-cell");
            return cell;
        });

        dateCol.setCellFactory(col -> {
            TableCell<FileEntry, Long> cell = new TableCell<>() {
                private final SimpleDateFormat fmt = new SimpleDateFormat("dd MMM yyyy HH:mm");
                @Override protected void updateItem(Long item, boolean empty) {
                    super.updateItem(item, empty);
                    setText(empty || item == null || item == 0 ? null : fmt.format(new Date(item)));
                }
            };
            cell.getStyleClass().add("date-cell");
            return cell;
        });

        // Bind sorted list to table
        SortedList<FileEntry> sorted = new SortedList<>(results);
        sorted.comparatorProperty().bind(resultTable.comparatorProperty());
        resultTable.setItems(sorted);

        // A fixed row height lets the virtual flow reuse a screenful of cells
        // instead of measuring one per result: filling 5,000 rows no longer
        // stalls the UI thread building ~20,000 cells.
        resultTable.setFixedCellSize(RESULTS_ROW_HEIGHT);
        // Share the window width in proportion to the columns instead of pinning
        // them at their pref widths, so the name column grows on a wide window.
        resultTable.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_ALL_COLUMNS);

        // Double-click to open
        resultTable.setRowFactory(tv -> {
            TableRow<FileEntry> row = new TableRow<>();
            row.setOnMouseClicked(e -> {
                if (e.getClickCount() == 2 && !row.isEmpty()) openEntry(row.getItem());
            });
            return row;
        });
    }

    private Image getSystemIconFor(FileEntry e) {
        String ext = getExtension(e.name());
        String key = e.isDirectory() ? ":DIR:" : (ext.isEmpty() ? ".tmp" : ext);

        return ICON_CACHE.computeIfAbsent(key, k -> {
            try {
                File f;
                if (e.isDirectory()) {
                    f = new File(System.getProperty("user.home"));
                } else {
                    // Reuse a single file per extension to avoid thousands of disk writes
                    f = new File(System.getProperty("java.io.tmpdir"), "findit_icon_ref" + key);
                    if (!f.exists()) {
                        f.createNewFile();
                        f.deleteOnExit();
                    }
                }

                Icon swingIcon = FileSystemView.getFileSystemView().getSystemIcon(f);
                if (swingIcon != null) {
                    BufferedImage img = new BufferedImage(
                            swingIcon.getIconWidth(), swingIcon.getIconHeight(), BufferedImage.TYPE_INT_ARGB);
                    swingIcon.paintIcon(null, img.getGraphics(), 0, 0);
                    return javafx.embed.swing.SwingFXUtils.toFXImage(img, null);
                }
            } catch (Exception ignored) {}
            return null;
        });
    }

    private String getExtension(String name) {
        int idx = name.lastIndexOf('.');
        return idx > 0 ? name.substring(idx) : "";
    }

    // ── Search Bar ────────────────────────────────────────────────────────────

    private void setupSearchBar() {
        clearBtn.setOnAction(e -> searchField.clear());
        searchField.textProperty().addListener((obs, o, n) -> {
            clearBtn.setVisible(!n.isEmpty());
            clearBtn.setManaged(!n.isEmpty());
            if (n.isEmpty()) {
                if (debounce != null) debounce.stop();
                results.clear();
                resultCountLabel.setText("0 results");
                showPlaceholder(PLACEHOLDER_TITLE, PLACEHOLDER_HINT);
            } else {
                scheduleSearch();
            }
        });
        Platform.runLater(searchField::requestFocus);
    }

    private void wireEngine() {
        int debounceMs = Settings.get().debounceMs();
        debounce = new PauseTransition(Duration.millis(debounceMs));
        debounce.setOnFinished(e -> runSearch());

        if (spinnerGlyph != null) {
            spinnerRotation = new RotateTransition(Duration.millis(900), spinnerGlyph);
            spinnerRotation.setByAngle(360);
            spinnerRotation.setCycleCount(Animation.INDEFINITE);
            spinnerRotation.setInterpolator(Interpolator.LINEAR);
        }

        reindexBtn.setOnAction(e -> {
            setSpinner(true);
            setStateLabel("Indexing...");
            fileIndexer.reindex();
        });

        settingsBtn.setOnAction(e -> openSettings());

        fileIndexer.onProgress(n -> Platform.runLater(() -> {
            setSpinner(true);
            stateLabel.setText("Scanning: " + String.format("%,d", n) + " files found so far…");
        }));

        fileIndexer.onDirScanned(dir -> Platform.runLater(() -> {
            String brief = dir.length() > 60 ? "…" + dir.substring(dir.length() - 57) : dir;
            stateLabel.setText("Scanning: " + brief);
        }));

        // Count off the FX thread so the UI never waits on the database.
        fileIndexer.onDone(() -> java.util.concurrent.CompletableFuture
                .supplyAsync(() -> indexStore == null ? 0L : indexStore.count())
                .thenAccept(cnt -> Platform.runLater(() -> {
                    setSpinner(false);
                    updateIndexCount((int) Math.min(Integer.MAX_VALUE, cnt));
                    stateLabel.setText("Watching (" + String.format("%,d", cnt) + " files)");
                })));
    }

    private void scheduleSearch() {
        if (debounce != null) { debounce.stop(); debounce.playFromStart(); }
    }

    private void runSearch() {
        String query = searchField.getText();
        if (query.isBlank()) return;

        int limit = Math.min(5000, Settings.get().maxResults());

        searchEngine.search(
                query,
                matchCaseBtn.isSelected(),
                wholeWordBtn.isSelected(),
                matchPathBtn.isSelected(),
                regexBtn.isSelected(),
                limit,
                (found, duration) -> Platform.runLater(() -> {
                    results.setAll(found);

                    StringBuilder note = new StringBuilder();
                    if (found.size() >= limit) note.append(" (capped)");
                    if (fileIndexer != null && fileIndexer.isIndexing()) note.append(" · index still building");

                    resultCountLabel.setText(String.format("%,d result%s (%,d ms)",
                            found.size(), found.size() == 1 ? "" : "s", duration) + note);

                    if (found.isEmpty()) {
                        showPlaceholder("No matches for \u201C" + shorten(query) + "\u201D",
                                "Try fewer terms, or switch off a filter with Alt+C / Alt+W / Alt+P / Alt+R");
                    } else {
                        showPlaceholder(PLACEHOLDER_TITLE, PLACEHOLDER_HINT);
                    }
                }));
    }

    // ── Context Menu ──────────────────────────────────────────────────────────

    private void setupContextMenu() {
        MenuItem openItem    = new MenuItem("Open");
        MenuItem openFolderItem = new MenuItem("Open Containing Folder");
        MenuItem copyPathItem = new MenuItem("Copy Path");
        MenuItem copyNameItem = new MenuItem("Copy Name");
        ContextMenu menu = new ContextMenu(openItem, openFolderItem,
                new SeparatorMenuItem(), copyPathItem, copyNameItem);

        openItem.setOnAction(e -> { FileEntry entry = resultTable.getSelectionModel().getSelectedItem(); if (entry != null) openEntry(entry); });
        openFolderItem.setOnAction(e -> { FileEntry entry = resultTable.getSelectionModel().getSelectedItem(); if (entry != null) openFolder(entry); });
        copyPathItem.setOnAction(e -> { FileEntry entry = resultTable.getSelectionModel().getSelectedItem(); if (entry != null) copyToClipboard(entry.path()); });
        copyNameItem.setOnAction(e -> { FileEntry entry = resultTable.getSelectionModel().getSelectedItem(); if (entry != null) copyToClipboard(entry.name()); });

        resultTable.setContextMenu(menu);
    }

    // ── Keyboard shortcuts ────────────────────────────────────────────────────

    private void setupKeyboardShortcuts() {
        searchField.sceneProperty().addListener((obs, o, scene) -> {
            if (scene == null) return;

            // Alt+C/W/P/R toggle the search modes
            scene.getAccelerators().put(KeyCombination.valueOf("Alt+C"), () -> matchCaseBtn.setSelected(!matchCaseBtn.isSelected()));
            scene.getAccelerators().put(KeyCombination.valueOf("Alt+W"), () -> wholeWordBtn.setSelected(!wholeWordBtn.isSelected()));
            scene.getAccelerators().put(KeyCombination.valueOf("Alt+P"), () -> matchPathBtn.setSelected(!matchPathBtn.isSelected()));
            scene.getAccelerators().put(KeyCombination.valueOf("Alt+R"), () -> regexBtn.setSelected(!regexBtn.isSelected()));

            scene.getAccelerators().put(KeyCombination.valueOf("Shortcut+F"), () -> {
                searchField.requestFocus();
                searchField.selectAll();
            });
            scene.getAccelerators().put(KeyCombination.valueOf("ESCAPE"), () -> {
                if (!searchField.getText().isEmpty()) searchField.clear();
                searchField.requestFocus();
            });

            // Type anywhere to search — the core loop of a launcher.
            scene.addEventFilter(KeyEvent.KEY_TYPED, e -> {
                String typed = e.getCharacter();
                if (typed == null || typed.isEmpty() || KeyEvent.CHAR_UNDEFINED.equals(typed)) return;
                if (e.isControlDown() || e.isAltDown() || e.isMetaDown()) return;
                if (e.getTarget() instanceof TextInputControl || e.getTarget() instanceof ComboBoxBase) return;
                if (typed.charAt(0) < 0x20) return;
                searchField.requestFocus();
                searchField.appendText(typed);
                e.consume();
            });
        });

        // Down jumps into the results, Enter opens the top hit.
        searchField.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.DOWN) {
                if (!resultTable.getItems().isEmpty()) {
                    resultTable.requestFocus();
                    resultTable.getSelectionModel().selectFirst();
                    resultTable.getFocusModel().focus(0);
                    e.consume();
                }
            } else if (e.getCode() == KeyCode.ENTER) {
                FileEntry first = resultTable.getItems().isEmpty() ? null : resultTable.getItems().get(0);
                if (first != null) {
                    openEntry(first);
                    e.consume();
                }
            }
        });

        resultTable.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER) {
                FileEntry selected = resultTable.getSelectionModel().getSelectedItem();
                if (selected != null) {
                    openEntry(selected);
                    e.consume();
                }
            } else if (e.getCode() == KeyCode.UP && resultTable.getSelectionModel().getSelectedIndex() <= 0) {
                searchField.requestFocus();
                e.consume();
            }
        });

        // Toggle buttons trigger re-search
        for (ToggleButton btn : List.of(matchCaseBtn, wholeWordBtn, matchPathBtn, regexBtn)) {
            btn.selectedProperty().addListener((obs, o, n) -> runSearch());
        }
    }

    // ── Settings Dialog ───────────────────────────────────────────────────────

    private void openSettings() {
        try {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("/com/findit/ui/SettingsDialog.fxml"));
            Scene dialogScene = new Scene(loader.load(), 750, 530);
            dialogScene.setFill(javafx.scene.paint.Color.TRANSPARENT);
            AppTheme.apply(dialogScene);

            Stage dialog = new Stage();
            dialog.initStyle(javafx.stage.StageStyle.TRANSPARENT);
            dialog.initOwner(primaryStage);
            dialog.initModality(Modality.APPLICATION_MODAL);
            dialog.setResizable(false);
            dialog.setScene(dialogScene);

            SettingsController ctrl = loader.getController();
            ctrl.init(dialog, hotkeyManager, () -> AppTheme.apply(scene));
            dialog.showAndWait();

            // Debounce may have changed
            debounce.setDuration(Duration.millis(Settings.get().debounceMs()));
        } catch (Exception e) {
            LOG.error("Failed to open settings", e);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void openEntry(FileEntry entry) {
        try { Desktop.getDesktop().open(new File(entry.path())); }
        catch (Exception e) { LOG.warn("Cannot open {}: {}", entry.path(), e.getMessage()); }
    }

    private void openFolder(FileEntry entry) {
        try {
            File f = new File(entry.path());
            File dir = entry.isDirectory() ? f : f.getParentFile();
            if (dir != null) Desktop.getDesktop().open(dir);
        } catch (Exception e) { LOG.warn("Cannot open folder for {}: {}", entry.path(), e.getMessage()); }
    }

    private void copyToClipboard(String text) {
        ClipboardContent content = new ClipboardContent();
        content.putString(text);
        Clipboard.getSystemClipboard().setContent(content);
    }

    // ── Public status update API (called from Main.java) ──────────────────────

    public void setStateLabel(String text) {
        Platform.runLater(() -> stateLabel.setText(text));
    }

    public void updateIndexCount(int count) { Platform.runLater(() -> indexCountLabel.setText(String.format("%,d files indexed", count))); }

    public void setSpinner(boolean visible) {
        Platform.runLater(() -> {
            indexingSpinner.setVisible(visible);
            indexingSpinner.setManaged(visible);
            if (spinnerRotation == null) return;
            if (visible) spinnerRotation.play();
            else spinnerRotation.stop();
        });
    }

    // ── Placeholder / styling helpers ─────────────────────────────────────────

    private void showPlaceholder(String title, String hint) {
        if (placeholderTitle != null) placeholderTitle.setText(title);
        if (placeholderHint != null) placeholderHint.setText(hint);
    }

    private static String shorten(String text) {
        String t = text == null ? "" : text.strip();
        return t.length() <= 42 ? t : t.substring(0, 41) + "\u2026";
    }

    /** Directory rows are tinted through a style class so the colour follows the theme. */
    private static void applyDirClass(javafx.scene.Node node, boolean isDirectory) {
        boolean has = node.getStyleClass().contains("dir-name");
        if (isDirectory && !has) node.getStyleClass().add("dir-name");
        else if (!isDirectory && has) node.getStyleClass().remove("dir-name");
    }

    /** Mirrors the maximise/restore state on the title-bar button. */
    private void bindTitleBarState() {
        if (maximizeBtn == null || primaryStage == null) return;
        maximizeBtn.textProperty().bind(Bindings.when(primaryStage.maximizedProperty())
                .then("\u25A2").otherwise("\u25A1"));
    }
}
