package com.findit.ui;

import com.findit.util.GlobalHotkeyManager;
import com.findit.util.Settings;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.IndexRange;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.Stage;
import javafx.stage.WindowEvent;
import org.controlsfx.control.ToggleSwitch;

import java.io.File;
import java.net.URI;

/**
 * Controller for SettingsDialog.fxml — frameless, dropshadow, left-nav, ControlsFX ToggleSwitch.
 */
public class SettingsController {

    private static final int MAX_RESULTS_MIN = 1;
    private static final int MAX_RESULTS_MAX = 1_000_000;
    private static final int DEBOUNCE_MIN = 0;
    private static final int DEBOUNCE_MAX = 5_000;

    // ── General page fields ───────────────────────────────────────────────────
    @FXML private ComboBox<String> themeCombo;
    @FXML private TextField        maxResultsField;
    @FXML private TextField        debounceField;
    @FXML private ToggleSwitch     watcherEnabledCheck;
    @FXML private ToggleSwitch     hotkeyEnabledCheck;
    @FXML private TextField        hotkeyComboField;
    @FXML private Label            hotkeyWarnLabel;
    @FXML private ToggleSwitch     startMinimizedCheck;
    @FXML private ToggleSwitch     showIconsCheck;

    // ── Exclusions page ───────────────────────────────────────────────────────
    @FXML private TextArea excludePathsArea;
    @FXML private Button   addExcludeBtn;
    @FXML private Button   removeExcludeBtn;

    // ── About page ────────────────────────────────────────────────────────────
    @FXML private Hyperlink githubLink;

    // ── Footer ────────────────────────────────────────────────────────────────
    @FXML private Button cancelBtn;
    @FXML private Button saveBtn;

    // ── Title bar (frameless) ─────────────────────────────────────────────────
    @FXML private HBox   settingsTitleBar;
    @FXML private Button settingsCloseBtn;

    // ── Left nav ──────────────────────────────────────────────────────────────
    @FXML private Button navGeneral;
    @FXML private Button navExclusions;
    @FXML private Button navAbout;

    // ── Pages (StackPane children) ────────────────────────────────────────────
    @FXML private VBox pageGeneral;
    @FXML private VBox pageExclusions;
    @FXML private VBox pageAbout;

    private Stage               stage;
    private GlobalHotkeyManager hotkeyManager;
    private Runnable            onThemeChanged;
    private double              dragOffsetX, dragOffsetY;

    @FXML
    private void initialize() {
        themeCombo.getItems().addAll("dark", "light");
        loadValues();

        // Sidebar navigation
        wireNav(navGeneral,    pageGeneral);
        wireNav(navExclusions, pageExclusions);
        wireNav(navAbout,      pageAbout);

        // Footer buttons
        if (cancelBtn != null) cancelBtn.setOnAction(e -> { if (stage != null) stage.close(); });
        if (saveBtn   != null) saveBtn.setOnAction(e -> save());

        // Add / remove path exclusions
        if (addExcludeBtn != null) {
            addExcludeBtn.setOnAction(e -> {
                DirectoryChooser chooser = new DirectoryChooser();
                chooser.setTitle("Select Path to Exclude");
                File dir = chooser.showDialog(stage);
                if (dir != null && excludePathsArea != null) {
                    String current = excludePathsArea.getText().trim();
                    excludePathsArea.setText(current.isEmpty() ? dir.getAbsolutePath()
                            : current + "\n" + dir.getAbsolutePath());
                }
            });
        }
        if (removeExcludeBtn != null) {
            removeExcludeBtn.setOnAction(e -> removeSelectedExclusion());
        }

        attachHotkeyRecorder();

        // GitHub hyperlink
        if (githubLink != null) {
            githubLink.setOnAction(e -> {
                try {
                    java.awt.Desktop.getDesktop().browse(new URI("https://github.com/kalaiselvan-arumugam/FindIT"));
                } catch (Exception ignored) {}
            });
        }

        // Title bar drag
        if (settingsTitleBar != null) {
            settingsTitleBar.setOnMousePressed(e -> {
                if (stage != null) {
                    dragOffsetX = e.getScreenX() - stage.getX();
                    dragOffsetY = e.getScreenY() - stage.getY();
                }
            });
            settingsTitleBar.setOnMouseDragged(e -> {
                if (stage != null) {
                    stage.setX(e.getScreenX() - dragOffsetX);
                    stage.setY(e.getScreenY() - dragOffsetY);
                }
            });
        }

        // Close button
        if (settingsCloseBtn != null) {
            settingsCloseBtn.setOnAction(e -> {
                if (stage != null)
                    stage.fireEvent(new WindowEvent(stage, WindowEvent.WINDOW_CLOSE_REQUEST));
            });
        }
    }

    /** Show the target page; highlight the clicked nav item. */
    private void wireNav(Button navBtn, VBox page) {
        if (navBtn == null || page == null) return;
        navBtn.setOnAction(e -> {
            for (VBox p : new VBox[]{pageGeneral, pageExclusions, pageAbout}) {
                if (p != null) { p.setVisible(false); p.setManaged(false); }
            }
            for (Button b : new Button[]{navGeneral, navExclusions, navAbout}) {
                if (b != null) b.getStyleClass().remove("settings-nav-active");
            }
            page.setVisible(true);
            page.setManaged(true);
            navBtn.getStyleClass().add("settings-nav-active");
        });
    }

    /** Called by MainController after FXML is loaded. */
    public void init(Stage stage, GlobalHotkeyManager hotkeyManager, Runnable onThemeChanged) {
        this.stage           = stage;
        this.hotkeyManager   = hotkeyManager;
        this.onThemeChanged  = onThemeChanged;
        loadValues();

        if (stage != null && stage.getScene() != null) {
            stage.getScene().addEventFilter(KeyEvent.KEY_PRESSED, e -> {
                if (e.getCode() == KeyCode.ESCAPE) {
                    stage.close();
                    e.consume();
                }
            });
        }
    }

    private void loadValues() {
        Settings s = Settings.get();
        if (themeCombo          != null) themeCombo.setValue(s.theme());
        if (maxResultsField     != null) maxResultsField.setText(String.valueOf(s.maxResults()));
        if (debounceField       != null) debounceField.setText(String.valueOf(s.debounceMs()));
        if (watcherEnabledCheck != null) watcherEnabledCheck.setSelected(s.watcherEnabled());
        if (hotkeyEnabledCheck  != null) hotkeyEnabledCheck.setSelected(s.hotkeyEnabled());
        if (hotkeyComboField    != null) hotkeyComboField.setText(s.hotkeyCombo());
        if (startMinimizedCheck != null) startMinimizedCheck.setSelected(s.startMinimized());
        if (showIconsCheck      != null) showIconsCheck.setSelected(s.showIcons());

        String excludes = s.excludePaths();
        if (excludePathsArea != null)
            excludePathsArea.setText(excludes.isEmpty() ? "" : excludes.replace(",", "\n"));
    }

    private void save() {
        Integer maxResults = readBoundedInt(maxResultsField, MAX_RESULTS_MIN, MAX_RESULTS_MAX);
        Integer debounce   = readBoundedInt(debounceField, DEBOUNCE_MIN, DEBOUNCE_MAX);

        // Keep the dialog open with the offending fields highlighted.
        if (maxResults == null || debounce == null) {
            showHotkeyWarning(false, null);
            return;
        }

        Settings s = Settings.get();
        if (themeCombo != null && themeCombo.getValue() != null) s.theme(themeCombo.getValue());
        s.maxResults(maxResults);
        s.debounceMs(debounce);
        if (watcherEnabledCheck != null)  s.watcherEnabled(watcherEnabledCheck.isSelected());
        if (hotkeyEnabledCheck  != null)  s.hotkeyEnabled(hotkeyEnabledCheck.isSelected());
        if (startMinimizedCheck != null)  s.startMinimized(startMinimizedCheck.isSelected());
        if (showIconsCheck      != null)  s.showIcons(showIconsCheck.isSelected());
        if (hotkeyComboField    != null)  s.hotkeyCombo(hotkeyComboField.getText().trim().toUpperCase());
        if (excludePathsArea    != null)  s.excludePaths(excludePathsArea.getText().trim().replace("\n", ","));

        s.flush();

        boolean hotkeyOk = hotkeyManager == null || hotkeyManager.apply();
        if (onThemeChanged != null) onThemeChanged.run();

        if (!hotkeyOk && s.hotkeyEnabled()) {
            showHotkeyWarning(true, null);
            return;
        }

        showHotkeyWarning(false, null);
        if (stage != null) stage.close();
    }

    // ── Validation ────────────────────────────────────────────────────────────

    private Integer readBoundedInt(TextField field, int min, int max) {
        if (field == null) return 0;
        String raw = field.getText() == null ? "" : field.getText().trim();
        try {
            int value = Integer.parseInt(raw);
            if (value < min || value > max) throw new NumberFormatException();
            setFieldError(field, false);
            return value;
        } catch (NumberFormatException e) {
            setFieldError(field, true);
            return null;
        }
    }

    private static void setFieldError(TextField field, boolean error) {
        if (field == null) return;
        boolean has = field.getStyleClass().contains("field-error");
        if (error && !has) field.getStyleClass().add("field-error");
        else if (!error && has) field.getStyleClass().remove("field-error");
    }

    private void showHotkeyWarning(boolean visible, String message) {
        if (hotkeyWarnLabel == null) return;
        if (message != null) hotkeyWarnLabel.setText(message);
        hotkeyWarnLabel.setVisible(visible);
        hotkeyWarnLabel.setManaged(visible);
    }

    // ── Hotkey capture ────────────────────────────────────────────────────────

    private void attachHotkeyRecorder() {
        if (hotkeyComboField == null) return;
        hotkeyComboField.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            KeyCode code = e.getCode();
            if (code == KeyCode.SHIFT || code == KeyCode.CONTROL || code == KeyCode.ALT || code == KeyCode.META) {
                e.consume();
                return;
            }

            String key = keyToken(code);
            if (key == null) {
                e.consume();
                return;
            }

            StringBuilder combo = new StringBuilder();
            if (e.isControlDown()) combo.append("CTRL+");
            if (e.isAltDown())     combo.append("ALT+");
            if (e.isShiftDown())   combo.append("SHIFT+");
            if (e.isMetaDown())    combo.append("WIN+");

            if (combo.length() == 0) {
                setFieldError(hotkeyComboField, true);
                showHotkeyWarning(true, "Use at least one modifier (CTRL, ALT, SHIFT or WIN).");
                e.consume();
                return;
            }

            setFieldError(hotkeyComboField, false);
            showHotkeyWarning(false, null);
            hotkeyComboField.setText(combo.append(key).toString());
            e.consume();
        });
    }

    /** Maps a key to the token GlobalHotkeyManager understands, or null if unsupported. */
    private static String keyToken(KeyCode code) {
        if (code == null) return null;
        if (code.isLetterKey() || code.isDigitKey()) return code.getName().toUpperCase();
        return switch (code) {
            case SPACE, ENTER, TAB, ESCAPE -> code.getName().toUpperCase();
            case F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12 -> code.getName();
            default -> null;
        };
    }

    // ── Exclusions ────────────────────────────────────────────────────────────

    /** Removes the selected text, or the last path when there is no selection. */
    private void removeSelectedExclusion() {
        if (excludePathsArea == null) return;
        String text = excludePathsArea.getText();
        if (text == null || text.isEmpty()) return;

        IndexRange selection = excludePathsArea.getSelection();
        if (selection != null && selection.getLength() > 0) {
            excludePathsArea.deleteText(selection);
            return;
        }

        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) end--;
        if (end == 0) return;

        int start = Math.max(text.lastIndexOf('\n', end - 1), text.lastIndexOf('\r', end - 1)) + 1;
        excludePathsArea.deleteText(start, end);
    }
}
