package com.example.demo;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.scene.Scene;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.text.Font;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.beans.value.ChangeListener;
import javafx.scene.input.ScrollEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class DualHexEditor extends Application {

    private ListView<Integer> leftView, rightView;
    private Label status;
    private HexFile leftFile, rightFile;
    private ExecutorService io;
    private boolean syncing; // guard flag to avoid feedback loops

    // keep references to current scrollbars & listeners so we can detach when refreshing
    private ScrollBar leftBar, rightBar;
    private ChangeListener<Number> leftListener, rightListener;

    // choose a fixed row height that looks good with Font("Monospaced", 13)
    private static final double FIXED_CELL_HEIGHT = 22.0;

    // --- Discrete scrolling toggle & parameters ---
    private boolean discreteScrollEnabled = true;   // default: ON
    private int rowsPerTick = 3;                    // how many rows per scroll "tick"

    // --- Diff index (rows that contain any difference): kept for status, not required for byte navigation ---
    private volatile List<Integer> diffRows = Collections.emptyList();
    private volatile boolean diffIndexReady = false;

    // --- Current byte-level diff selection (row, byte) ---
    private volatile int currentDiffRow = -1;
    private volatile int currentDiffByte = -1;

    @Override
    public void start(Stage stage) {
        io = Executors.newVirtualThreadPerTaskExecutor();

        leftView = new ListView<>();
        rightView = new ListView<>();
        // Diff-highlighting cells for both panes, with current diff (row, byte) supplier
        leftView.setCellFactory(v -> new DiffHexRowCell(() -> leftFile, () -> rightFile, () -> currentDiffRow, () -> currentDiffByte));
        rightView.setCellFactory(v -> new DiffHexRowCell(() -> rightFile, () -> leftFile, () -> currentDiffRow, () -> currentDiffByte));
        leftView.setPlaceholder(new Label("Open left file"));
        rightView.setPlaceholder(new Label("Open right file"));

        // ✅ Make both lists use the same fixed row height
        leftView.setFixedCellSize(FIXED_CELL_HEIGHT);
        rightView.setFixedCellSize(FIXED_CELL_HEIGHT);

        status = new Label("Ready");

        SplitPane split = new SplitPane(leftView, rightView);
        split.setOrientation(Orientation.HORIZONTAL);
        split.setDividerPositions(0.5);

        BorderPane root = new BorderPane();
        root.setTop(buildMenu(stage));
        root.setCenter(split);
        root.setBottom(new ToolBar(status));

        Scene scene = new Scene(root, 1200, 720);
        stage.setTitle("Dual Hex Editor (JavaFX, Java 21)");
        stage.setScene(scene);
        stage.show();

        // --- Keyboard shortcuts ---
        // F1: open left, F2: open right, F3: next differing byte, F4: prev differing byte
        // F5: goto left offset, F6: goto right offset

        scene.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            boolean ctrl = e.isControlDown();
            switch (e.getCode()) {
                case F1 -> {
                    e.consume();
                    if (ctrl) closeSide(true); else openFile(stage, true);
                }
                case F2 -> {
                    e.consume();
                    if (ctrl) closeSide(false); else openFile(stage, false);
                }
                case F3 -> { e.consume(); navigateToNextDiffByte(); }
                case F4 -> { e.consume(); navigateToPrevDiffByte(); }
                case F5 -> { e.consume(); showGotoDialog(true); }
                case F6 -> { e.consume(); showGotoDialog(false); }
                default -> { /* no-op */ }
            }
        });


        // Install scroll sync after skins exist
        Platform.runLater(() -> {
            installScrollSync();
            installScrollEventSync();
            installSelectionSync();
        });

        stage.setOnCloseRequest(evt -> shutdown());
    }

    @Override
    public void stop() {
        shutdown();
    }

    private void shutdown() {
        try {
            if (leftFile != null) leftFile.close();
            if (rightFile != null) rightFile.close();
        } catch (IOException ignored) {}
        detachScrollSync();
        detachScrollEventSync();
        detachSelectionSync();
        if (io != null) io.shutdown();
        Platform.exit();
    }

    private MenuBar buildMenu(Stage stage) {
        Menu fileMenu = new Menu("File");

        MenuItem openLeft = new MenuItem("Open Left… (F1)");
        openLeft.setOnAction(e -> openFile(stage, true));

        MenuItem openRight = new MenuItem("Open Right… (F2)");
        openRight.setOnAction(e -> openFile(stage, false));

        MenuItem closeLeft = new MenuItem("Close Left (CTRL+F1)");
        closeLeft.setOnAction(e -> closeSide(true));

        MenuItem closeRight = new MenuItem("Close Right (CTRL+F2)");
        closeRight.setOnAction(e -> closeSide(false));

        MenuItem exit = new MenuItem("Exit");
        exit.setOnAction(e -> shutdown());

        fileMenu.getItems().addAll(openLeft, openRight, closeLeft, closeRight, new SeparatorMenuItem(), exit);

        Menu viewMenu = new Menu("View");
        Menu bytesPerRow = new Menu("Bytes per row");
        ToggleGroup group = new ToggleGroup();
        for (int bpr : new int[]{8, 16, 32}) {
            RadioMenuItem item = new RadioMenuItem(Integer.toString(bpr));
            item.setToggleGroup(group);
            if (bpr == 16) item.setSelected(true);
            item.setOnAction(e -> {
                if (leftFile != null) leftFile.setBytesPerRow(bpr);
                if (rightFile != null) rightFile.setBytesPerRow(bpr);
                refreshSide(true);
                refreshSide(false);
                // current diff selection becomes invalid when BPR changes
                clearCurrentDiffSelection();
                rebuildDiffIndexAsync(); // recompute rows-with-diffs for status
            });
            bytesPerRow.getItems().add(item);
        }
        viewMenu.getItems().add(bytesPerRow);

        // --- Discrete scroll toggle ---
        CheckMenuItem discreteToggle = new CheckMenuItem("Discrete scroll (row-by-row)");
        discreteToggle.setSelected(discreteScrollEnabled);
        discreteToggle.setOnAction(e -> discreteScrollEnabled = discreteToggle.isSelected());
        viewMenu.getItems().add(discreteToggle);

        // Optional: adjust rows per tick
        Menu rowsMenu = new Menu("Rows per scroll");
        ToggleGroup rowsGroup = new ToggleGroup();
        for (int r : new int[]{1, 2, 3, 5, 8}) {
            RadioMenuItem rItem = new RadioMenuItem(Integer.toString(r));
            rItem.setToggleGroup(rowsGroup);
            if (r == rowsPerTick) rItem.setSelected(true);
            rItem.setOnAction(e -> rowsPerTick = r);
            rowsMenu.getItems().add(rItem);
        }
        viewMenu.getItems().add(rowsMenu);

        Menu navigateMenu = new Menu("Navigate");
        MenuItem gotoLeft = new MenuItem("Goto Left Offset… (F5)");
        gotoLeft.setOnAction(e -> showGotoDialog(true));
        MenuItem gotoRight = new MenuItem("Goto Right Offset… (F6)");
        gotoRight.setOnAction(e -> showGotoDialog(false));
        MenuItem nextDiff = new MenuItem("Next differing BYTE (F3)");
        nextDiff.setOnAction(e -> navigateToNextDiffByte());
        MenuItem prevDiff = new MenuItem("Prev differing BYTE (F4)");
        prevDiff.setOnAction(e -> navigateToPrevDiffByte());
        navigateMenu.getItems().addAll(gotoLeft, gotoRight, new SeparatorMenuItem(), nextDiff, prevDiff);

        return new MenuBar(fileMenu, viewMenu, navigateMenu);
    }

    private void openFile(Stage stage, boolean left) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(left ? "Open Left Binary File" : "Open Right Binary File");
        java.io.File file = chooser.showOpenDialog(stage);
        if (file == null) return;

        io.submit(() -> {
            try {
                HexFile newHex = new HexFile(Path.of(file.toURI()));
                Platform.runLater(() -> {
                    try {
                        if (left && leftFile != null) leftFile.close();
                        if (!left && rightFile != null) rightFile.close();
                    } catch (IOException ignored) {}
                    if (left) {
                        leftFile = newHex;
                        refreshSide(true);
                        status.setText(String.format("Left: %s (%d bytes)", file.getName(), leftFile.size()));
                    } else {
                        rightFile = newHex;
                        refreshSide(false);
                        status.setText(String.format("Right: %s (%d bytes)", file.getName(), rightFile.size()));
                    }
                    clearCurrentDiffSelection();
                    rebuildDiffIndexAsync(); // whenever either side opens, try to build diff index
                });
            } catch (IOException ex) {
                Platform.runLater(() -> showError("Open error", ex));
            }
        });
    }

    private void closeSide(boolean left) {
        io.submit(() -> {
            try {
                if (left && leftFile != null) leftFile.close();
                if (!left && rightFile != null) rightFile.close();
            } catch (IOException ex) {
                Platform.runLater(() -> showError("Close error", ex));
            } finally {
                Platform.runLater(() -> {
                    if (left) {
                        leftFile = null;
                        leftView.getItems().clear();
                        status.setText("Closed left");
                    } else {
                        rightFile = null;
                        rightView.getItems().clear();
                        status.setText("Closed right");
                    }
                    // Clear diff state
                    diffRows = Collections.emptyList();
                    diffIndexReady = false;
                    clearCurrentDiffSelection();

                    // Bars may be recreated; reinstall sync on next pulse
                    Platform.runLater(() -> {
                        installScrollSync();
                        installScrollEventSync();
                        installSelectionSync();
                    });
                });
            }
        });
    }

    private void refreshSide(boolean left) {
        HexFile hf = left ? leftFile : rightFile;
        ListView<Integer> view = left ? leftView : rightView;
        if (hf == null) {
            view.getItems().clear();
            return;
        }
        long rows = hf.rows();
        if (rows > Integer.MAX_VALUE) {
            showErrorText("File too large: " + rows);
            return;
        }
        view.getItems().setAll(HexUtils.indexRange(rows));
        view.scrollTo(0);
        // Bars and flows can be rebuilt when items change; reinstall sync
        Platform.runLater(() -> {
            installScrollSync();
            installScrollEventSync();
            installSelectionSync();
        });
    }

    private void showGotoDialog(boolean left) {
        HexFile hf = left ? leftFile : rightFile;
        ListView<Integer> view = left ? leftView : rightView;
        if (hf == null) return;

        TextInputDialog dlg = new TextInputDialog();
        dlg.setTitle(left ? "Goto Left Offset" : "Goto Right Offset");
        dlg.setHeaderText("Enter offset (hex with 0x prefix or plain decimal)");
        dlg.setContentText("Offset:");
        Optional<String> res = dlg.showAndWait();
        res.ifPresent(text -> {
            try {
                long offset = HexUtils.parseOffset(text);
                long rowIndex = Math.floorDiv(offset, hf.getBytesPerRow());
                int idx = (int) Math.min(Math.max(0, rowIndex), Math.max(0, hf.rows() - 1));
                view.scrollTo(idx);
                view.getSelectionModel().clearAndSelect(idx);
                // Reset current byte selection (we jumped arbitrarily)
                clearCurrentDiffSelection();
                status.setText(String.format("%s goto 0x%X (row %d)", left ? "Left" : "Right", offset, idx));
            } catch (Exception ex) {
                showError("Invalid offset", ex);
            }
        });
    }

    // --- Row-index scroll sync (precise top row matching) using scrollbar values ---

    private void installScrollSync() {
        detachScrollSync(); // prevent duplicate listeners after refresh

        leftBar  = getVerticalScrollBar(leftView);
        rightBar = getVerticalScrollBar(rightView);
        if (leftBar == null || rightBar == null) return;

        leftListener = (obs, oldV, newV) -> {
            if (syncing) return;
            syncing = true;
            int top = firstVisibleIndex(leftView);
            scrollToSafe(rightView, rightFile, top);
            syncing = false;
        };

        rightListener = (obs, oldV, newV) -> {
            if (syncing) return;
            syncing = true;
            int top = firstVisibleIndex(rightView);
            scrollToSafe(leftView, leftFile, top);
            syncing = false;
        };

        leftBar.valueProperty().addListener(leftListener);
        rightBar.valueProperty().addListener(rightListener);
    }

    private void detachScrollSync() {
        if (leftBar != null && leftListener != null) {
            leftBar.valueProperty().removeListener(leftListener);
        }
        if (rightBar != null && rightListener != null) {
            rightBar.valueProperty().removeListener(rightListener);
        }
        leftBar = null;
        rightBar = null;
        leftListener = null;
        rightListener = null;
    }

    /** Additionally: discrete SCROLL handling (no smooth/inertia) for both panes. */
    private void installScrollEventSync() {
        detachScrollEventSync();

        leftView.addEventFilter(ScrollEvent.SCROLL, e -> {
            if (!discreteScrollEnabled) return; // let default smooth behavior happen
            if (syncing) return;
            e.consume(); // prevent smooth scrolling

            int step = computeRowStep(e, rowsPerTick);
            if (step == 0) return;

            syncing = true;
            int topLeft = firstVisibleIndex(leftView);
            int newTopLeft = Math.max(0, topLeft - step); // negative delta -> scroll down: larger row index
            scrollToSafe(leftView, leftFile, newTopLeft);

            // After moving left, align right to same top row
            scrollToSafe(rightView, rightFile, newTopLeft);
            syncing = false;
        });

        rightView.addEventFilter(ScrollEvent.SCROLL, e -> {
            if (!discreteScrollEnabled) return;
            if (syncing) return;
            e.consume();

            int step = computeRowStep(e, rowsPerTick);
            if (step == 0) return;

            syncing = true;
            int topRight = firstVisibleIndex(rightView);
            int newTopRight = Math.max(0, topRight - step);
            scrollToSafe(rightView, rightFile, newTopRight);

            scrollToSafe(leftView, leftFile, newTopRight);
            syncing = false;
        });
    }

    private void detachScrollEventSync() {
        // For a demo we rely on the ListView item reset to not stack filters.
        // If you prefer explicit removal, store the filters in fields and call removeEventFilter.
    }

    /** Also sync when selection changes (keyboard navigation UP/DOWN/PAGE keys). */
    private void installSelectionSync() {
        detachSelectionSync();

        leftView.getSelectionModel().selectedIndexProperty().addListener((obs, oldIdx, newIdx) -> {
            if (syncing) return;
            syncing = true;
            int top = firstVisibleIndex(leftView);
            scrollToSafe(rightView, rightFile, top);
            syncing = false;
        });

        rightView.getSelectionModel().selectedIndexProperty().addListener((obs, oldIdx, newIdx) -> {
            if (syncing) return;
            syncing = true;
            int top = firstVisibleIndex(rightView);
            scrollToSafe(leftView, leftFile, top);
            syncing = false;
        });
    }

    private void detachSelectionSync() {
        // Same note as filters; keep references if you want explicit remove.
    }

    /** Normalize ScrollEvent into integer rows to scroll. */
    private static int computeRowStep(ScrollEvent e, int rowsPerTick) {
        // Prefer text units if provided by OS/device
        if (e.getTextDeltaYUnits() == ScrollEvent.VerticalTextScrollUnits.LINES) {
            double lines = e.getTextDeltaY(); // positive == up, negative == down
            if (lines > 0) return rowsPerTick;       // scrolling up -> show earlier rows -> decrease index
            if (lines < 0) return -rowsPerTick;      // scrolling down -> later rows -> increase index
            return 0;
        }
        // Fallback to pixel delta (touchpad smooth):
        double dy = e.getDeltaY(); // positive up, negative down
        if (dy > 0) return rowsPerTick;
        if (dy < 0) return -rowsPerTick;
        return 0;
    }

    /** Find the vertical ScrollBar of a ListView via CSS lookup. */
    private static ScrollBar getVerticalScrollBar(ListView<?> lv) {
        for (Node n : lv.lookupAll(".scroll-bar")) {
            if (n instanceof ScrollBar) {
                ScrollBar sb = (ScrollBar) n;
                if (sb.getOrientation() == Orientation.VERTICAL) return sb;
            }
        }
        return null;
    }

    /**
     * Strict row-index: find the index of the first visible cell.
     * Uses reflection to call VirtualFlow#getFirstVisibleCell() (or alternative) if available.
     */
    private static int firstVisibleIndex(ListView<?> lv) {
        Node flow = lv.lookup(".virtual-flow");
        if (flow == null) {
            // Fallback: use selected or focused index if flow isn't ready yet
            int sel = lv.getSelectionModel().getSelectedIndex();
            int foc = lv.getFocusModel().getFocusedIndex();
            return Math.max(0, Math.max(sel, foc));
        }
        try {
            // Common method name in JavaFX skins
            java.lang.reflect.Method m = flow.getClass().getMethod("getFirstVisibleCell");
            Object cell = m.invoke(flow);
            if (cell instanceof javafx.scene.control.IndexedCell) {
                return ((javafx.scene.control.IndexedCell<?>) cell).getIndex();
            }
        } catch (NoSuchMethodException e) {
            // Some versions use a different name; attempt alternative
            try {
                java.lang.reflect.Method m2 = flow.getClass().getMethod("getFirstVisibleCellWithinViewPort");
                Object cell = m2.invoke(flow);
                if (cell instanceof javafx.scene.control.IndexedCell) {
                    return ((javafx.scene.control.IndexedCell<?>) cell).getIndex();
                }
            } catch (ReflectiveOperationException ignored) {
                // fall through to selection/focus fallback
            }
        } catch (ReflectiveOperationException e) {
            // fall through to selection/focus fallback
        }

        int sel = lv.getSelectionModel().getSelectedIndex();
        int foc = lv.getFocusModel().getFocusedIndex();
        return Math.max(0, Math.max(sel, foc));
    }

    /** Scroll safely (bounds-checked) to a target row in the given view/file. */
    private static void scrollToSafe(ListView<Integer> view, HexFile hf, int targetRow) {
        if (hf == null) return;
        long rows = hf.rows();
        if (rows <= 0) return;
        int idx = Math.max(0, Math.min(targetRow, (int) Math.min(rows - 1, Integer.MAX_VALUE)));
        view.scrollTo(idx);
    }

    // --- Diff index build (row-level) & status ---

    private void rebuildDiffIndexAsync() {
        // Only compute if both files are present
        if (leftFile == null || rightFile == null) {
            diffRows = Collections.emptyList();
            diffIndexReady = false;
            return;
        }
        // Align on bytes-per-row
        if (leftFile.getBytesPerRow() != rightFile.getBytesPerRow()) {
            diffRows = Collections.emptyList();
            diffIndexReady = false;
            return;
        }

        final int bpr = leftFile.getBytesPerRow();
        status.setText("Building diff index…");

        io.submit(() -> {
            try {
                long rowsA = leftFile.rows();
                long rowsB = rightFile.rows();
                long rows = Math.max(rowsA, rowsB);

                List<Integer> out = new ArrayList<>();
                for (long row = 0; row < rows; row++) {
                    long offset = row * bpr;

                    byte[] aBytes = leftFile.readRowBytes(row);
                    byte[] bBytes = rightFile.readRowBytes(row);

                    int aValid = (offset >= leftFile.size()) ? 0 : (int) Math.min(bpr, leftFile.size() - offset);
                    int bValid = (offset >= rightFile.size()) ? 0 : (int) Math.min(bpr, rightFile.size() - offset);

                    boolean rowDiff = false;
                    for (int i = 0; i < bpr; i++) {
                        boolean aHas = i < aValid;
                        boolean bHas = i < bValid;
                        if (aHas != bHas) { rowDiff = true; break; }
                        if (aHas) {
                            int av = aBytes[i] & 0xFF;
                            int bv = bBytes[i] & 0xFF;
                            if (av != bv) { rowDiff = true; break; }
                        }
                    }
                    if (rowDiff) out.add((int) row);
                }

                Platform.runLater(() -> {
                    diffRows = out;
                    diffIndexReady = true;
                    status.setText(out.isEmpty() ? "No differences found" : ("Differences: " + out.size() + " row(s)"));
                });
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    diffRows = Collections.emptyList();
                    diffIndexReady = false;
                    showError("Diff index build error", ex);
                });
            }
        });
    }

    private void clearCurrentDiffSelection() {
        currentDiffRow = -1;
        currentDiffByte = -1;
        leftView.refresh();
        rightView.refresh();
    }

    // --- BYTE-level navigation (F3/F4) ---

    /** Jump to the next differing byte (wrap-around). */
    private void navigateToNextDiffByte() {
        if (!readyForByteDiff()) return;

        final int bpr = leftFile.getBytesPerRow();
        // Start from current selection if any, else from current top row
        int startRow = (currentDiffRow >= 0) ? currentDiffRow : firstVisibleIndex(leftView);
        int startByte = (currentDiffByte >= 0) ? currentDiffByte : -1;

        int[] pos = findNextDiffByte(startRow, startByte, bpr);
        if (pos == null) {
            status.setText("No differing bytes found");
            return;
        }
        applyDiffSelection(pos[0], pos[1], bpr, true);
    }

    /** Jump to the previous differing byte (wrap-around). */
    private void navigateToPrevDiffByte() {
        if (!readyForByteDiff()) return;

        final int bpr = leftFile.getBytesPerRow();
        int startRow = (currentDiffRow >= 0) ? currentDiffRow : firstVisibleIndex(leftView);
        int startByte = (currentDiffByte >= 0) ? currentDiffByte : bpr; // start from after the byte
        int[] pos = findPrevDiffByte(startRow, startByte, bpr);
        if (pos == null) {
            status.setText("No differing bytes found");
            return;
        }
        applyDiffSelection(pos[0], pos[1], bpr, false);
    }

    /** Ensure both files are present and aligned for byte-level comparison. */
    private boolean readyForByteDiff() {
        if (leftFile == null || rightFile == null) {
            status.setText("Open both files to navigate byte differences");
            return false;
        }
        if (leftFile.getBytesPerRow() != rightFile.getBytesPerRow()) {
            status.setText("Bytes-per-row mismatch—set the same value on both sides");
            return false;
        }
        return true;
    }

    /** Apply selection (row+byte), scroll both panes, and refresh cells to show row highlight. */
    private void applyDiffSelection(int row, int byteIdx, int bpr, boolean forward) {
        currentDiffRow = row;
        currentDiffByte = byteIdx;

        // Scroll both panes to the selected row; sync flag prevents feedback loops
        syncing = true;
        scrollToSafe(leftView, leftFile, row);
        scrollToSafe(rightView, rightFile, row);
        syncing = false;

        leftView.refresh();
        rightView.refresh();

        long offset = (long) row * bpr + byteIdx;
        status.setText((forward ? "Next" : "Prev") + " diff at row " + row +
                ", byte " + byteIdx + " (offset 0x" + Long.toHexString(offset).toUpperCase() + ")");
    }

    /**
     * Find next differing byte starting from (startRow, startByteExclusive).
     * Wraps around end to beginning. Returns {row, byte} or null.
     */
    private int[] findNextDiffByte(int startRow, int startByteExclusive, int bpr) {
        long rows = Math.max(leftFile.rows(), rightFile.rows());
        if (rows <= 0) return null;

        // pass 1: startRow..rows-1
        for (long row = startRow; row < rows; row++) {
            int iStart = (row == startRow) ? (startByteExclusive + 1) : 0;
            int idx = firstDiffByteAtRow(row, iStart, bpr);
            if (idx >= 0) return new int[]{(int) row, idx};
        }
        // pass 2: 0..startRow
        for (long row = 0; row <= startRow && row < rows; row++) {
            int idx = firstDiffByteAtRow(row, 0, bpr);
            if (idx >= 0) return new int[]{(int) row, idx};
        }
        return null;
    }

    /**
     * Find previous differing byte starting from (startRow, startByteStart).
     * Wraps around beginning to end. Returns {row, byte} or null.
     */
    private int[] findPrevDiffByte(int startRow, int startByteStart, int bpr) {
        long rows = Math.max(leftFile.rows(), rightFile.rows());
        if (rows <= 0) return null;

        // pass 1: startRow..0
        for (long row = startRow; row >= 0; row--) {
            int iStart = (row == startRow) ? (startByteStart - 1) : (bpr - 1);
            int idx = lastDiffByteAtRow(row, iStart, bpr);
            if (idx >= 0) return new int[]{(int) row, idx};
            if (row == 0) break; // avoid overflow
        }
        // pass 2: rows-1..startRow
        for (long row = rows - 1; row >= startRow; row--) {
            int idx = lastDiffByteAtRow(row, bpr - 1, bpr);
            if (idx >= 0) return new int[]{(int) row, idx};
            if (row == 0) break;
        }
        return null;
    }

    /** Return first differing byte index in a row starting at iStart, or -1 if none. */
    private int firstDiffByteAtRow(long row, int iStart, int bpr) {
        long offset = row * bpr;

        byte[] aBytes = safeReadRow(leftFile, row);
        byte[] bBytes = safeReadRow(rightFile, row);

        int aValid = (offset >= leftFile.size()) ? 0 : (int) Math.min(bpr, leftFile.size() - offset);
        int bValid = (offset >= rightFile.size()) ? 0 : (int) Math.min(bpr, rightFile.size() - offset);

        for (int i = Math.max(0, iStart); i < bpr; i++) {
            boolean aHas = i < aValid;
            boolean bHas = i < bValid;
            if (aHas != bHas) return i;
            if (aHas) {
                int av = aBytes[i] & 0xFF;
                int bv = bBytes[i] & 0xFF;
                if (av != bv) return i;
            }
        }
        return -1;
    }

    /** Return last differing byte index in a row starting at iStart (descending), or -1 if none. */
    private int lastDiffByteAtRow(long row, int iStart, int bpr) {
        long offset = row * bpr;

        byte[] aBytes = safeReadRow(leftFile, row);
        byte[] bBytes = safeReadRow(rightFile, row);

        int aValid = (offset >= leftFile.size()) ? 0 : (int) Math.min(bpr, leftFile.size() - offset);
        int bValid = (offset >= rightFile.size()) ? 0 : (int) Math.min(bpr, rightFile.size() - offset);

        for (int i = Math.min(iStart, bpr - 1); i >= 0; i--) {
            boolean aHas = i < aValid;
            boolean bHas = i < bValid;
            if (aHas != bHas) return i;
            if (aHas) {
                int av = aBytes[i] & 0xFF;
                int bv = bBytes[i] & 0xFF;
                if (av != bv) return i;
            }
        }
        return -1;
    }

    private static byte[] safeReadRow(HexFile hf, long row) {
        try {
            return hf.readRowBytes(row);
        } catch (IOException e) {
            // Return zeros; validity masks prevent false positives
            return new byte[hf.getBytesPerRow()];
        }
    }

    private void showError(String title, Exception ex) {
        ex.printStackTrace();
        Alert a = new Alert(Alert.AlertType.ERROR);
        a.setTitle(title);
        a.setHeaderText(title);
        a.setContentText(ex.getMessage());
        a.showAndWait();
        status.setText(title + ": " + ex.getMessage());
    }

    private void showErrorText(String text) {
        Alert a = new Alert(Alert.AlertType.ERROR);
        a.setTitle("Error");
        a.setHeaderText("Error");
        a.setContentText(text);
        a.showAndWait();
        status.setText(text);
    }

    public static void main(String[] args) {
        launch(args);
    }

    // ---------- Inner classes ----------

    static final class HexFile implements Closeable {
        private final Path path;
        private final FileChannel channel;
        private final long size;

        private int bytesPerRow = 16;

        private final int pageSize = 64 * 1024;
        private long cachedPageStart = -1;
        private int cachedPageLength = 0;
        private final byte[] cachedPage = new byte[pageSize];

        HexFile(Path path) throws IOException {
            this.path = Objects.requireNonNull(path);
            this.channel = FileChannel.open(path, StandardOpenOption.READ);
            this.size = channel.size();
        }

        long size() { return size; }
        int getBytesPerRow() { return bytesPerRow; }

        void setBytesPerRow(int bpr) {
            if (bpr <= 0 || (bpr & (bpr - 1)) != 0) {
                throw new IllegalArgumentException("bytesPerRow must be a power of two and > 0");
            }
            this.bytesPerRow = bpr;
        }

        long rows() { return (size + bytesPerRow - 1) / bytesPerRow; }

        /**
         * Robust read that tolerates short pages and odd edge cases:
         * - Clamps chunk size to non-negative
         * - If cache has nothing usable for a valid range, falls back to a direct channel read
         */
        byte[] readRowBytes(long rowIndex) throws IOException {
            long offset = rowIndex * bytesPerRow;
            byte[] out = new byte[bytesPerRow];
            if (offset >= size) return out;

            int toRead = (int) Math.min(bytesPerRow, size - offset);
            int copied = 0;

            while (copied < toRead) {
                long pos = offset + copied;
                ensurePage(pos);

                int pageOffset = (int) (pos - cachedPageStart);
                int pageAvailable = (cachedPageLength <= 0) ? 0 : Math.max(0, Math.min(cachedPageLength - pageOffset, pageSize - pageOffset));
                int remaining = toRead - copied;

                if (pageAvailable <= 0) {
                    // Fallback: direct read into the output buffer for the remaining part
                    ByteBuffer buf = ByteBuffer.wrap(out, copied, remaining);
                    int n = channel.read(buf, pos);
                    if (n <= 0) break; // nothing more we can do; should not happen given toRead
                    copied += n;
                    continue;
                }

                int chunk = Math.min(pageAvailable, remaining);
                if (chunk > 0) {
                    System.arraycopy(cachedPage, pageOffset, out, copied, chunk);
                    copied += chunk;
                } else {
                    // Defensive: avoid tight loop
                    break;
                }
            }
            return out;
        }

        private void ensurePage(long position) throws IOException {
            long pageStart = (position / pageSize) * pageSize;
            if (pageStart != cachedPageStart) {
                ByteBuffer buf = ByteBuffer.wrap(cachedPage);
                cachedPageLength = 0;
                buf.clear();
                int n = channel.read(buf, pageStart);
                cachedPageStart = pageStart;
                cachedPageLength = (n < 0) ? 0 : n;
            }
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }

    /**
     * Diff-aware row cell:
     * - Renders per-byte hex labels and ASCII labels.
     * - Highlights SAME bytes (rgba(144,238,144,0.35)) and DIFF bytes (rgba(255,182,193,0.35)).
     * - Bytes beyond EOF on either side are treated as NEUTRAL (no highlight),
     *   unless one side has a valid byte and the other doesn't -> considered DIFF.
     * - If peer's bytesPerRow differs, we render without comparison for this row (neutral).
     * - If this row is the "current" diff selection, the entire row gets a soft pink background.
     */
    static final class DiffHexRowCell extends ListCell<Integer> {
        private final java.util.function.Supplier<HexFile> selfSupplier;
        private final java.util.function.Supplier<HexFile> peerSupplier;
        private final java.util.function.Supplier<Integer> currentRowSupplier;
        private final java.util.function.Supplier<Integer> currentByteSupplier;

        private final Label offsetLabel = new Label();
        private final HBox hexBox = new HBox();
        private final HBox asciiBox = new HBox();
        private final HBox rowBox = new HBox();

        private final Font mono = Font.font("Monospaced", 13);

        // Styles
        private static final String PAD = "-fx-padding: 0 2 0 2;";
        private static final String SAME_BG = "-fx-background-color: rgba(144,238,144,0.35);" + PAD;
        private static final String DIFF_BG = "-fx-background-color: rgba(255,182,193,0.35);" + PAD;
        private static final String NEUTRAL = PAD;

        // Row highlight when navigating to a specific diff byte
        private static final String ROW_HL = "-fx-background-color: rgba(255,182,193,0.25);";

        DiffHexRowCell(java.util.function.Supplier<HexFile> selfSupplier,
                       java.util.function.Supplier<HexFile> peerSupplier,
                       java.util.function.Supplier<Integer> currentRowSupplier,
                       java.util.function.Supplier<Integer> currentByteSupplier) {
            this.selfSupplier = selfSupplier;
            this.peerSupplier = peerSupplier;
            this.currentRowSupplier = currentRowSupplier;
            this.currentByteSupplier = currentByteSupplier;

            offsetLabel.setFont(mono);
            offsetLabel.setMinWidth(120);

            hexBox.setSpacing(6);
            asciiBox.setSpacing(6);

            rowBox.setSpacing(16);
            rowBox.setPadding(new Insets(2, 8, 2, 8));
            rowBox.getChildren().addAll(offsetLabel, hexBox, asciiBox);
        }

        @Override
        protected void updateItem(Integer rowIndex, boolean empty) {
            super.updateItem(rowIndex, empty);
            if (empty || rowIndex == null) {
                setGraphic(null);
                setText(null);
                return;
            }
            HexFile self = selfSupplier.get();
            HexFile peer = peerSupplier.get();
            if (self == null) {
                setGraphic(null);
                return;
            }

            long offset = (long) rowIndex * self.getBytesPerRow();
            offsetLabel.setText(HexUtils.formatOffset(offset));

            // Prepare boxes
            hexBox.getChildren().clear();
            asciiBox.getChildren().clear();

            byte[] aBytes;
            try {
                aBytes = self.readRowBytes(rowIndex);
            } catch (IOException e) {
                setIoError(e);
                return;
            }

            final int bytesPerRow = self.getBytesPerRow();

            // Only compare when peer exists AND uses the same BPR (row alignment)
            boolean comparable = (peer != null) && (peer.getBytesPerRow() == bytesPerRow);
            byte[] bBytes = null;
            long bSize = -1;
            if (comparable) {
                try {
                    bBytes = peer.readRowBytes(rowIndex);
                    bSize = peer.size();
                } catch (IOException e) {
                    // If peer I/O fails, skip comparison for this row
                    comparable = false;
                }
            }

            long aSize = self.size();
            int aValid = (offset >= aSize) ? 0 : (int) Math.min(bytesPerRow, aSize - offset);
            int bValid = (comparable ? ((offset >= bSize) ? 0 : (int) Math.min(bytesPerRow, bSize - offset)) : 0);

            Integer curRow = currentRowSupplier.get();
            boolean highlightRow = (curRow != null && curRow >= 0 && curRow.equals(rowIndex));
            rowBox.setStyle(highlightRow ? ROW_HL : "");

            for (int i = 0; i < bytesPerRow; i++) {
                int aVal = aBytes[i] & 0xFF;
                boolean aHas = i < aValid;

                boolean bHas = false;
                int bVal = 0;
                if (comparable && bBytes != null) {
                    bVal = bBytes[i] & 0xFF;
                    bHas = i < bValid;
                }

                boolean highlightSame = comparable && aHas && bHas && aVal == bVal;
                boolean highlightDiff =
                        comparable && ((aHas && bHas && aVal != bVal) || (aHas && !bHas) || (!aHas && bHas));

                String style = highlightSame ? SAME_BG : (highlightDiff ? DIFF_BG : NEUTRAL);

                // Hex label (two-digit uppercase)
                Label hexLbl = new Label(String.format("%02X", aVal));
                hexLbl.setFont(mono);
                hexLbl.setStyle(style);
                hexBox.getChildren().add(hexLbl);

                // Optional wider spacer after 8th byte for readability
                if ((i + 1) % 8 == 0 && i != bytesPerRow - 1) {
                    Region spacer = new Region();
                    spacer.setMinWidth(8);
                    spacer.setPrefWidth(8);
                    spacer.setMaxWidth(8);
                    hexBox.getChildren().add(spacer);
                }

                // ASCII label
                char ch = toPrintableAscii(aVal);
                Label asciiLbl = new Label(String.valueOf(ch));
                asciiLbl.setFont(mono);
                asciiLbl.setStyle(style);
                asciiBox.getChildren().add(asciiLbl);

                if ((i + 1) % 8 == 0 && i != bytesPerRow - 1) {
                    Region spacer2 = new Region();
                    spacer2.setMinWidth(8);
                    spacer2.setPrefWidth(8);
                    spacer2.setMaxWidth(8);
                    asciiBox.getChildren().add(spacer2);
                }
            }

            setGraphic(rowBox);
        }

        private void setIoError(IOException e) {
            hexBox.getChildren().clear();
            asciiBox.getChildren().clear();
            hexBox.getChildren().add(new Label("[I/O error]"));
            setGraphic(rowBox);
        }

        private static char toPrintableAscii(int v) {
            return (v >= 32 && v <= 126) ? (char) v : '.';
        }
    }

    static final class HexUtils {
        static String formatOffset(long offset) {
            return String.format("%016X:", offset);
        }

        static List<Integer> indexRange(long n) {
            if (n > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Too many rows");
            }
            List<Integer> list = new ArrayList<>((int) n);
            for (int i = 0; i < n; i++) list.add(i);
            return list;
        }

        static long parseOffset(String s) {
            String t = s.trim();
            if (t.isEmpty()) throw new IllegalArgumentException("Empty input");
            if (t.startsWith("0x") || t.startsWith("0X")) {
                return Long.parseUnsignedLong(t.substring(2), 16);
            } else if (t.endsWith("h") || t.endsWith("H")) {
                return Long.parseUnsignedLong(t.substring(0, t.length() - 1), 16);
            } else {
                return Long.parseLong(t);
            }
        }
    }
}
