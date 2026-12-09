package com.findit;

import com.findit.model.FileEntry;
import com.findit.ui.AppTheme;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.fxml.FXMLLoader;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Guards the results-table layout, which the engine tests cannot see.
 *
 * The table pins every row to {@link MainController#RESULTS_ROW_HEIGHT} pixels,
 * so a padding change in base.css can silently clip the text in half. These tests
 * load the real window with the real theme chain and measure the laid-out cells.
 */
class UiLayoutTest {

    private static final String FXML = "/com/findit/ui/MainWindow.fxml";
    private static final List<String> THEMES = List.of("dark", "light");
    /** A long real-world name: the row must fit one full line of it. */
    private static final FileEntry SAMPLE = new FileEntry(
            "Annual Report 2025 - Final Draft.docx",
            "C:\\Users\\me\\Documents\\Annual Report 2025 - Final Draft.docx",
            1024L, 1_700_000_000_000L, false);

    private static boolean fxReady;

    @BeforeAll
    static void startToolkit() {
        try {
            CountDownLatch started = new CountDownLatch(1);
            Platform.startup(started::countDown);
            fxReady = started.await(30, TimeUnit.SECONDS);
        } catch (IllegalStateException alreadyRunning) {
            fxReady = true;
        } catch (Throwable t) {
            fxReady = false;
        }
    }

    @AfterAll
    static void stopToolkit() {
        if (fxReady) {
            Platform.exit();
        }
    }

    @Test
    void rowHeightFitsTheTextInBothThemes() throws Exception {
        assumeTrue(fxReady, "JavaFX toolkit did not start");
        for (String theme : THEMES) {
            String where = "[" + theme + "] ";
            runOnFx(() -> {
                Scene scene = loadScene(theme);
                TableView<FileEntry> table = table(scene);
                table.setItems(FXCollections.observableArrayList(SAMPLE));
                // Second pass: the virtual flow creates cells during layout, so
                // they only get their CSS on the pass after that.
                scene.getRoot().applyCss();
                scene.getRoot().layout();
                scene.getRoot().applyCss();
                scene.getRoot().layout();

                TableCell<?, ?> cell = filledCell(table);
                double padding = cell.getPadding().getTop() + cell.getPadding().getBottom();
                double needed = cell.prefHeight(-1);   // text + padding, from real CSS
                double row = table.getFixedCellSize();

                assertTrue(padding > 0, where + "cell padding missing — base.css not applied");
                assertTrue(row >= needed,
                        String.format("%srows clip their text: row=%.1f needs=%.1f", where, row, needed));
                assertTrue(row <= needed + 8,
                        String.format("%srow height wastes space: row=%.1f needs=%.1f", where, row, needed));
                return null;
            });
        }
    }

    @Test
    void nameColumnHasRoomAndSharesTheWindowWidth() throws Exception {
        assumeTrue(fxReady, "JavaFX toolkit did not start");
        runOnFx(() -> {
            TableView<FileEntry> table = table(loadScene(THEMES.get(0)));
            TableColumn<FileEntry, ?> name = table.getColumns().get(0);

            assertEquals("Name", name.getText());
            assertTrue(name.getPrefWidth() >= 400,
                    "Name column is too narrow for real file names: " + name.getPrefWidth());
            assertTrue(name.getMinWidth() >= 180,
                    "Name column can collapse to " + name.getMinWidth() + "px");
            // Without this policy the columns stay at their pref widths and a
            // wider window never gives the name column more room.
            assertEquals(TableView.CONSTRAINED_RESIZE_POLICY_ALL_COLUMNS,
                    table.getColumnResizePolicy(),
                    "columns must share the window width proportionally");
            return null;
        });
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static Scene loadScene(String theme) throws Exception {
        Parent root = new FXMLLoader(UiLayoutTest.class.getResource(FXML)).load();
        Scene scene = new Scene(root, 1200, 800);
        AppTheme.apply(scene, theme);   // base.css + theme, exactly as the app does
        return scene;
    }

    @SuppressWarnings("unchecked")
    private static TableView<FileEntry> table(Scene scene) {
        Node node = scene.getRoot().lookup("#resultTable");
        assertNotNull(node, "results table missing from " + FXML);
        return (TableView<FileEntry>) node;
    }

    /** A laid-out cell that holds real text; empty cells would measure nothing. */
    private static TableCell<?, ?> filledCell(TableView<?> table) {
        for (Node node : table.lookupAll(".table-cell")) {
            if (node instanceof TableCell<?, ?> cell
                    && cell.getText() != null && !cell.getText().isEmpty()) {
                return cell;
            }
        }
        return fail("no populated table cell was laid out — the table did not render");
    }

    private static <T> T runOnFx(Callable<T> work) throws Exception {
        CompletableFuture<T> result = new CompletableFuture<>();
        Platform.runLater(() -> {
            try {
                result.complete(work.call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return result.get(60, TimeUnit.SECONDS);
    }
}
