package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;

import javafx.application.Platform;
import javafx.beans.property.BooleanProperty;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.Slider;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Rectangle;
import javafx.stage.Stage;
import javafx.stage.Window;
import qupath.lib.common.ThreadTools;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.regions.RegionRequest;

/**
 * Shows one tile large, to correct what the rules marked on it, with every step of
 * preprocessing below it. It stays open: clicking another tile updates it.
 */
class TileWindow {

	private static final Logger logger = LoggerFactory.getLogger(TileWindow.class);

	private static final int SIZE = 448;
	/** Size of the large picture on screen. */
	private static final double VIEW = 600;
	private static final double PREVIEW = 112;
	private static final double MAX_ZOOM = 16;
	/** Pixels of the marks at least this large on screen get a grid. */
	private static final double GRID_PX = 8;
	private static final double SIDE = 330;
	private static final int MASK_COLOR = 0xFFE000;
	private static final int RBC_COLOR = 0x00E050;
	private static final int GLASS_COLOR = 0x30A0FF;

	private enum Tool {
		WAND, PEN, ERASE, MOVE
	}

	/** The pictures below the large one. FILTERING shows what the rules or the user marked. */
	private enum Step {
		RAW("Raw"), FILTERING("Filtering"), MASKED("After masking"), FINAL("Final"),
		CHANGE("Colour change");

		private final String label;

		Step(String label) {
			this.label = label;
		}
	}

	/** What the pictures of a tile are made from. All but raw are null if the tile has no image. */
	private static class Loaded {
		BufferedImage raw;
		/** The raw tile with every pixel of the slide, for zooming in. */
		BufferedImage full;
		/** What preprocessing found: ink, blood and glass. */
		BufferedImage found;
		/** The marks ({@link Corrections#MASKED}, {@link Corrections#BLOOD}): the user's if there are any, otherwise the rules'. */
		BufferedImage mask;
		/** What the rules mark. */
		BufferedImage rules;
		BufferedImage finalTile;
		/** The raw tile at the size of the final one. */
		BufferedImage small;
	}

	/** What the window asks of its owner. */
	interface Owner {

		/** Go to the next (1) or previous (-1) tile. */
		void step(int direction);

		/** The marks of the tile shown were saved or removed. */
		void saved();

		/** The marks of the tile shown are right: go on. */
		void done();

		/** Return to the tile done last. */
		void back();

		/** The user closed the window. */
		void closed();
	}

	private final Owner owner;
	/** Whether the pictures are those of the user's marks or of the rules'. Shared with the slide. */
	private final BooleanProperty mine;
	/** The thresholds the user is trying on the slide, or null if they are the config's. */
	private Decisions tried;
	private final VBox drawTools = new VBox(8);
	private final Label rulesNote = new Label("This is what the rules mark. Press X, or start drawing, to go back to yours.");
	private final Stage stage = new Stage();
	private final ExecutorService pool = Executors.newSingleThreadExecutor(
			ThreadTools.createThreadFactory("tile-review-window-", true));

	private final Label title = new Label();
	private final Label decision = new Label();
	private final Label last = new Label();
	private final Label details = new Label();
	private final ImageView large = new ImageView();
	private final Circle cursor = new Circle();
	private final Pane canvas = new Pane(large, cursor);
	private final HBox previews = new HBox(8);
	private final VBox maskTools = new VBox(8);
	private final ToggleGroup tools = new ToggleGroup();
	private final ToggleButton nonTissue = new ToggleButton("Not tissue  (N)");
	private final ToggleButton blood = new ToggleButton("Blood  (R)");
	private final Label tissue = new Label();
	private final Label result = new Label();
	private final Label zoomText = new Label();
	private final Label help = new Label();
	/** Radius on screen. The smallest fits in one pixel of the marks even when not zoomed in. */
	private final Slider brush = new Slider(0.5, 80, 16);
	private final Slider wand = new Slider(20, 200, Wand.RADIUS);

	/** The latest tile asked for. Results for an earlier one are thrown away. */
	private volatile ReviewTile current;
	private SlideReview review;
	/** Null if corrections can't be kept. */
	private Corrections corrections;
	private Loaded loaded;
	private Step shown = Step.FILTERING;
	private boolean showRaw;
	/** How much the large picture is enlarged, and its top left corner as a fraction of the tile. */
	private double zoom = 1;
	private double viewX;
	private double viewY;
	private boolean panning;
	/** Whether the marks are outlined on a picture that doesn't show them itself: once the user changes them there. */
	private boolean outlined;
	private final HBox key = new HBox(16);
	private final Node glassKey = keyEntry(GLASS_COLOR, "Glass (empty background)");
	private boolean drawing;
	private final ArrayDeque<BufferedImage> undo = new ArrayDeque<>();
	private double lastX;
	private double lastY;
	/** The mark being drawn, or 0 while erasing. */
	private int drawValue;
	/** The raw tile as the wand sees it, made when it is first used on a tile. */
	private Wand wandImage;

	TileWindow(Window window, BooleanProperty mine, Owner owner) {
		this.owner = owner;
		this.mine = mine;
		mine.addListener((v, o, n) -> versionChanged());

		title.setStyle("-fx-font-weight: bold; -fx-font-size: 1.2em;");
		var gap = new Region();
		HBox.setHgrow(gap, Priority.ALWAYS);
		last.setStyle("-fx-text-fill: derive(-fx-text-base-color, 30%);");
		var top = new HBox(10, button("\u25C0 Previous", "Up arrow", () -> owner.step(-1)),
				button("Next \u25B6", "Down arrow", () -> owner.step(1)), title, gap, last,
				button("\u2212", "Zoom out (scroll down, or -)", () -> zoomBy(1 / 1.5)), zoomText,
				button("+", "Zoom in (scroll up, or +)", () -> zoomBy(1.5)), button("Fit", "Whole tile (0)", this::fit));
		top.setAlignment(Pos.CENTER_LEFT);
		top.setPadding(new Insets(10));

		large.setFitWidth(VIEW);
		large.setFitHeight(VIEW);
		cursor.setFill(null);
		cursor.setStroke(Color.BLACK);
		cursor.setMouseTransparent(true);
		cursor.setVisible(false);
		canvas.setMinSize(VIEW, VIEW);
		canvas.setMaxSize(VIEW, VIEW);
		canvas.setClip(new Rectangle(VIEW, VIEW));
		installDrawing();
		key.getChildren().setAll(keyEntry(MASK_COLOR, "Not tissue (masked)"),
				keyEntry(RBC_COLOR, "Blood (kept, colour not normalised)"), glassKey);
		var left = new VBox(8, canvas, key, previews);
		left.setPadding(new Insets(0, 10, 10, 10));

		details.setWrapText(true);
		buildMaskTools();
		rulesNote.setWrapText(true);
		for (var node : List.of(result, maskTools, drawTools, rulesNote))
			node.managedProperty().bind(node.visibleProperty());
		result.setWrapText(true);
		rulesNote.setVisible(!mine.get());
		drawTools.setVisible(mine.get());
		var version = new HBox(8, new Label("Show"), ReviewPane.versionToggle(mine), new Label("switch with X"));
		version.setAlignment(Pos.CENTER_LEFT);
		var side = new VBox(12, version, decision, result, maskTools, new Separator(), details);
		side.setPadding(new Insets(0, 14, 10, 4));
		var scroll = new ScrollPane(side);
		scroll.setFitToWidth(true);
		scroll.setPrefWidth(SIDE + 30);
		scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
		scroll.setFocusTraversable(false);
		scroll.setStyle("-fx-background-color: transparent;");

		var root = new BorderPane(scroll);
		root.setTop(top);
		root.setLeft(left);
		var scene = new Scene(root, VIEW + SIDE + 60, VIEW + PREVIEW + 125);
		scene.addEventFilter(KeyEvent.KEY_PRESSED, this::keyPressed);
		scene.addEventFilter(KeyEvent.KEY_RELEASED, e -> {
			if (e.getCode() == KeyCode.SPACE) {
				setShowRaw(false);
				e.consume();
			}
		});
		stage.initOwner(window);
		stage.setTitle("Tile");
		stage.setScene(scene);
		stage.setOnCloseRequest(e -> owner.closed());
	}

	private static Button button(String text, String key, Runnable action) {
		var button = new Button(text);
		// The keyboard belongs to the shortcuts: Space must not press the last button clicked
		button.setFocusTraversable(false);
		button.setTooltip(new Tooltip(key));
		button.setOnAction(e -> action.run());
		return button;
	}

	private static Node keyEntry(int color, String text) {
		var swatch = new Rectangle(12, 12, Color.rgb(color >> 16 & 0xFF, color >> 8 & 0xFF, color & 0xFF));
		swatch.setStroke(Color.GRAY);
		var entry = new HBox(5, swatch, new Label(text));
		entry.setAlignment(Pos.CENTER_LEFT);
		return entry;
	}

	private static Label heading(String text) {
		var label = new Label(text);
		label.setStyle("-fx-font-weight: bold;");
		return label;
	}

	private void buildMaskTools() {
		var row = new HBox(6, tool("Wand  (W)", Tool.WAND), tool("Pen  (P)", Tool.PEN),
				tool("Erase  (E)", Tool.ERASE), tool("Move  (H)", Tool.MOVE));
		tools.selectedToggleProperty().addListener((v, o, n) -> {
			if (n == null) {
				// One is always chosen
				o.setSelected(true);
				return;
			}
			updateSize();
		});
		for (var slider : List.of(brush, wand)) {
			slider.setFocusTraversable(false);
			slider.managedProperty().bind(slider.visibleProperty());
			HBox.setHgrow(slider, Priority.ALWAYS);
		}
		// RadioButtons in effect: one of the two is always chosen
		var marks = new ToggleGroup();
		for (var button : List.of(nonTissue, blood)) {
			button.setFocusTraversable(false);
			button.setToggleGroup(marks);
			button.setMaxWidth(Double.MAX_VALUE);
			HBox.setHgrow(button, Priority.ALWAYS);
		}
		nonTissue.setTooltip(new Tooltip("Ink, folds, debris: masked, so the model sees white"));
		blood.setTooltip(new Tooltip("Kept, but left out of the stain normalisation"));
		marks.selectedToggleProperty().addListener((v, o, n) -> {
			if (n == null) {
				o.setSelected(true);
				return;
			}
			nonTissue.setStyle(nonTissue.isSelected() ? "-fx-base: #ffe000;" : "");
			blood.setStyle(blood.isSelected() ? "-fx-base: #00c050;" : "");
		});
		nonTissue.setSelected(true);
		tissue.setWrapText(true);
		choose(Tool.WAND);
		var size = new HBox(8, new Label("Size"), brush, wand);
		size.managedProperty().bind(size.visibleProperty());
		size.visibleProperty().bind(brush.visibleProperty().or(wand.visibleProperty()));
		size.setAlignment(Pos.CENTER_LEFT);
		help.setWrapText(true);
		var done = button("Done, next tile  (Enter)", "The marks are right, whether you changed them or not", this::done);
		done.setMaxWidth(Double.MAX_VALUE);
		done.setPrefHeight(44);
		done.setStyle("-fx-font-size: 1.2em; -fx-font-weight: bold; -fx-text-fill: #00875f;");
		drawTools.getChildren().setAll(new HBox(6, nonTissue, blood), row, size, help,
				new HBox(6, button("Undo", "Ctrl+Z", this::undo),
						button("Reset", "Back to what the rules marked", this::resetMask)));
		maskTools.getChildren().setAll(done, new Separator(), heading("Is everything marked that should be?"), tissue,
				rulesNote, drawTools);
	}

	private ToggleButton tool(String text, Tool tool) {
		var button = new ToggleButton(text);
		button.setFocusTraversable(false);
		button.setUserData(tool);
		button.setToggleGroup(tools);
		button.setMaxWidth(Double.MAX_VALUE);
		HBox.setHgrow(button, Priority.ALWAYS);
		return button;
	}

	private Tool selectedTool() {
		var toggle = tools.getSelectedToggle();
		return toggle == null ? null : (Tool)toggle.getUserData();
	}

	private void choose(Tool tool) {
		tools.getToggles().stream().filter(t -> t.getUserData() == tool).forEach(tools::selectToggle);
	}

	private void updateSize() {
		boolean isWand = selectedTool() == Tool.WAND;
		boolean isMove = selectedTool() == Tool.MOVE;
		help.setText(isMove ? "Drag to move the picture. Scroll to zoom." : (isWand ? "Click or drag: it selects what looks alike, inside the circle."
				: "Drag to draw.") + " Right button erases. Ctrl+scroll changes the size.\n"
				+ "Scroll to zoom. Drag with the middle button, or Ctrl, to move.");
		wand.setVisible(isWand);
		brush.setVisible(!isWand && !isMove);
		cursor.setVisible(false);
		cursor.radiusProperty().bind((isWand ? wand : brush).valueProperty());
		cursor.setStrokeWidth(isWand ? 0.5 : 1);
	}

	private void keyPressed(KeyEvent e) {
		var code = e.getCode();
		if (e.isShortcutDown()) {
			if (code != KeyCode.Z)
				return;
			undo();
		} else {
			switch (code) {
				case LEFT -> showNext(-1);
				case RIGHT -> showNext(1);
				case UP -> owner.step(-1);
				case DOWN -> owner.step(1);
				case BACK_SPACE -> owner.back();
				case ESCAPE -> {
					stage.close();
					owner.closed();
				}
				case SPACE -> setShowRaw(true);
				case X -> {
					if (!drawing)
						mine.set(!mine.get());
				}
				case N -> nonTissue.setSelected(true);
				case R -> blood.setSelected(true);
				case W -> choose(Tool.WAND);
				case P -> choose(Tool.PEN);
				case E -> choose(Tool.ERASE);
				case H -> choose(Tool.MOVE);
				case ENTER, M -> done();
				case PLUS, ADD, EQUALS -> zoomBy(1.5);
				case MINUS, SUBTRACT -> zoomBy(1 / 1.5);
				case DIGIT0, NUMPAD0 -> fit();
				default -> {
					return;
				}
			}
		}
		e.consume();
	}

	void hide() {
		current = null;
		stage.hide();
	}

	/** @param tried what the thresholds tried on the slide lead to, or null if they are the config's */
	void setTried(Decisions tried) {
		this.tried = tried;
		describe();
	}

	private void versionChanged() {
		rulesNote.setVisible(!mine.get());
		drawTools.setVisible(mine.get());
		if (loaded != null)
			refresh();
	}

	/** The marks of the version shown. */
	private BufferedImage marks() {
		return mine.get() ? loaded.mask : loaded.rules;
	}

	/** The final tile of the version shown. */
	private BufferedImage finalTile() {
		return mine.get() ? corrected(review, current, loaded.finalTile, loaded.small, loaded.rules, loaded.mask)
				: loaded.finalTile;
	}

	/** Say which tile was done last. */
	void setLast(String text) {
		last.setText(text);
	}

	/**
	 * @param corrections where to keep the user's corrections, or null if they can't be kept
	 */
	void show(SlideReview review, ImageServer<BufferedImage> server, ReviewTile tile, Corrections corrections) {
		current = tile;
		loaded = null;
		drawing = false;
		wandImage = null;
		undo.clear();
		this.review = review;
		this.corrections = corrections;
		shown = Step.FILTERING;
		outlined = false;
		key.setVisible(false);
		result.setVisible(false);
		zoom = 1;
		viewX = 0;
		viewY = 0;
		panning = false;
		zoomText.setText("1\u00D7");
		title.setText("Column " + tile.col() + ", row " + tile.row());
		describe();
		if (!stage.isShowing())
			stage.show();
		pool.execute(() -> {
			if (current != tile)
				return;
			var result = new Loaded();
			String error = null;
			try {
				result.raw = readRaw(review, server, tile, SIZE);
				result.full = readRaw(review, server, tile, Math.clamp(review.tilePx, SIZE, 1024));
				if (tile.hasImage()) {
					result.finalTile = review.readFinal(tile);
					result.found = review.readMask(tile);
					result.rules = markedByRules(review, result.found);
					result.small = scale(result.raw, result.finalTile.getWidth());
					result.mask = corrections == null ? null : corrections.readMask(tile);
					if (result.mask == null || result.mask.getWidth() != result.found.getWidth()
							|| result.mask.getHeight() != result.found.getHeight())
						result.mask = copy(result.rules);
				}
			} catch (IOException | RuntimeException e) {
				logger.warn("Could not load tile {}", tile.key(), e);
				error = "Could not load every image: " + e.getMessage();
			}
			var message = error;
			Platform.runLater(() -> {
				if (current != tile)
					return;
				if (message != null) {
					// Without every image, a mask drawn here could be wrong
					large.setImage(null);
					previews.getChildren().clear();
					maskTools.setVisible(false);
					details.setText(message + "\n\n" + details.getText());
					return;
				}
				loaded = result;
				maskTools.setVisible(corrections != null && result.mask != null);
				cursor.setVisible(false);
				refresh();
			});
		});
	}

	/** Update the texts, e.g. after the marks were saved. */
	private void describe() {
		if (current == null)
			return;
		decision.setText("Rules: " + current.status());
		decision.setStyle(badge(current.status()));
		var text = describe(review, current);
		if (corrections != null && corrections.hasMask(current))
			text = "\u2713 You checked this tile.\n" + text;
		if (tried != null)
			text = "With the thresholds you are trying on the slide: " + tried.status(current) + ".\n" + text;
		details.setText(text);
	}

	private static String badge(String status) {
		var color = StatusColors.get(status);
		return String.format(Locale.ROOT, "-fx-font-weight: bold; -fx-font-size: 1.15em; "
				+ "-fx-padding: 4 10 4 10; -fx-background-radius: 4; -fx-text-fill: white; "
				+ "-fx-background-color: rgb(%d,%d,%d);", color.getRed(), color.getGreen(), color.getBlue());
	}

	/**
	 * What should happen to a tile, from how much tissue the marks leave. Any other reason than too little
	 * tissue, such as blur, is up to the rules.
	 *
	 * @param min the least share of tissue to keep a tile, or null if the config has no such rule
	 */
	static String expected(String status, double tissue, Double min) {
		if (min == null || !Corrections.isAboutTissue(status))
			return status;
		return tissue >= min ? Corrections.KEPT : Corrections.TOO_LITTLE;
	}

	private static Double minTissue(SlideReview review) {
		var value = review.filters.get("min_tissue_after_masking");
		return value == null || value.isJsonNull() ? null : value.getAsDouble();
	}

	private void describeResult() {
		result.setVisible(loaded.mask != null);
		if (loaded.mask == null)
			return;
		double after = tissueShare(loaded.found, loaded.mask);
		var min = minTissue(review);
		tissue.setText("Tissue: " + percent(tissueShare(loaded.found, null)) + " before masking, " + percent(tissueShare(loaded.found, marks())) + " after"
				+ (min == null ? "" : " (at least " + percent(min) + " to keep the tile)"));
		var status = expected(current.status(), after, min);
		if (status.equals(current.status())) {
			result.setText(Corrections.isAboutTissue(status) ? "The marks give the same result."
					: "The marks don't change this result.");
			result.setStyle("-fx-font-weight: normal; -fx-font-size: 1em; -fx-padding: 0; -fx-text-fill: -fx-text-base-color; "
					+ "-fx-background-color: transparent;");
		} else {
			result.setText("With your marks: " + status);
			result.setStyle(badge(status));
		}
	}

	private void show(Step step) {
		shown = step;
		outlined = false;
		if (loaded != null)
			refresh();
	}

	/** Show the picture before or after this one; the first follows the last. */
	private void showNext(int direction) {
		if (drawing || loaded == null || loaded.mask == null)
			return;
		var steps = Step.values();
		show(steps[Math.floorMod(shown.ordinal() + direction, steps.length)]);
	}

	private void setShowRaw(boolean raw) {
		if (showRaw == raw || drawing)
			return;
		showRaw = raw;
		refreshLarge();
	}

	private BufferedImage picture(Step step) {
		if (loaded.mask == null)
			return loaded.raw;
		return switch (step) {
			case RAW -> loaded.raw;
			case FILTERING -> highlight(loaded.raw, loaded.found, marks());
			case MASKED -> whiteOut(loaded.raw, marks());
			case FINAL -> scale(finalTile(), SIZE);
			// At the size of the final tile, or the lost detail would hide the change of colour
			case CHANGE -> difference(scale(scale(whiteOut(loaded.raw, marks()), loaded.finalTile.getWidth()), SIZE),
					scale(finalTile(), SIZE));
		};
	}

	private void refreshLarge() {
		if (loaded == null)
			return;
		boolean marks = !showRaw && loaded.mask != null && (outlined || shown == Step.FILTERING);
		large.setImage(SwingFXUtils.toFXImage(paintLarge(marks), null));
		key.setVisible(marks);
		glassKey.setVisible(shown == Step.FILTERING);
	}

	/** The part of the shown picture that is in view, at the size of the screen, so outlines stay thin. */
	private BufferedImage paintLarge(boolean marks) {
		int size = (int)VIEW;
		var step = showRaw || loaded.mask == null ? Step.RAW : shown;
		var base = switch (step) {
			case RAW, FILTERING, MASKED -> loaded.full;
			case FINAL -> finalTile();
			case CHANGE -> picture(step);
		};
		var out = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
		var g = out.createGraphics();
		double scale = VIEW * zoom / base.getWidth();
		// Far in, every pixel of the model's picture should be seen as it is. The slide itself is smoothed:
		// its pixels are finer than those of the marks, and cells are easier to recognise without blocks
		g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, scale >= 3 && base != loaded.full
				? java.awt.RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR
				: java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		g.translate(-viewX * VIEW * zoom, -viewY * VIEW * zoom);
		g.scale(scale, scale);
		g.drawImage(base, 0, 0, null);
		g.dispose();
		if (loaded.mask == null || step == Step.RAW && !marks)
			return out;

		int w = loaded.mask.getWidth();
		int h = loaded.mask.getHeight();
		int[] mask = marks().getRaster().getSamples(0, 0, w, h, 0, (int[])null);
		int[] found = loaded.found.getRaster().getSamples(0, 0, w, h, 0, (int[])null);
		var cols = new int[size];
		var rows = new int[size];
		for (int i = 0; i < size; i++) {
			cols[i] = Math.clamp((int)((viewX + (i + 0.5) / (VIEW * zoom)) * w), 0, w - 1);
			rows[i] = Math.clamp((int)((viewY + (i + 0.5) / (VIEW * zoom)) * h), 0, h - 1);
		}
		boolean grid = marks && VIEW * zoom / w >= GRID_PX;
		for (int y = 0; y < size; y++) {
			int row = rows[y] * w;
			int up = rows[Math.max(0, y - 2)] * w;
			int down = rows[Math.min(size - 1, y + 2)] * w;
			for (int x = 0; x < size; x++) {
				int at = row + cols[x];
				int mark = mask[at];
				int rgb = out.getRGB(x, y);
				if (step == Step.MASKED && mark == Corrections.MASKED)
					rgb = 0xFFFFFF;
				if (marks) {
					int color = mark == Corrections.BLOOD ? RBC_COLOR : MASK_COLOR;
					if (grid && (x > 0 && cols[x] != cols[x - 1] || y > 0 && rows[y] != rows[y - 1]))
						rgb = blend(rgb, blend(rgb, 0x808080));
					if (mark != 0 && (mask[row + cols[Math.max(0, x - 2)]] != mark
							|| mask[row + cols[Math.min(size - 1, x + 2)]] != mark
							|| mask[up + cols[x]] != mark || mask[down + cols[x]] != mark))
						rgb = color;
					else if (step == Step.FILTERING && mark != 0)
						rgb = blend(rgb, blend(rgb, color));
					else if (step == Step.FILTERING && (found[at] & SlideReview.GLASS) != 0)
						rgb = blend(rgb, GLASS_COLOR);
				}
				out.setRGB(x, y, rgb);
			}
		}
		return out;
	}

	private void zoomBy(double factor) {
		zoomBy(factor, VIEW / 2, VIEW / 2);
	}

	/** Zoom, keeping what is at a position on the screen where it is. */
	private void zoomBy(double factor, double x, double y) {
		if (loaded == null || drawing)
			return;
		double atX = viewX + x / (VIEW * zoom);
		double atY = viewY + y / (VIEW * zoom);
		zoom = Math.clamp(zoom * factor, 1, MAX_ZOOM);
		view(atX - x / (VIEW * zoom), atY - y / (VIEW * zoom));
	}

	private void fit() {
		zoomBy(0);
	}

	private void view(double x, double y) {
		viewX = Math.clamp(x, 0, 1 - 1 / zoom);
		viewY = Math.clamp(y, 0, 1 - 1 / zoom);
		zoomText.setText(String.format(Locale.ROOT, zoom < 9.95 && zoom > 1 ? "%.1f\u00D7" : "%.0f\u00D7", zoom));
		refreshLarge();
	}

	/** Draw every picture again from what is loaded. */
	private void refresh() {
		describeResult();
		refreshLarge();
		var views = new ArrayList<Node>();
		if (loaded.mask != null) {
			for (var step : Step.values()) {
				var view = new ImageView(SwingFXUtils.toFXImage(picture(step), null));
				view.setFitWidth(PREVIEW);
				view.setFitHeight(PREVIEW);
				var frame = new VBox(view);
				frame.setStyle("-fx-padding: 2; -fx-background-color: " + (step == shown ? "#0096c9;" : "transparent;"));
				var box = new VBox(2, frame, new Label(step.label));
				box.setOnMousePressed(e -> show(step));
				Tooltip.install(box, new Tooltip("Left and right arrow"));
				views.add(box);
			}
		}
		previews.getChildren().setAll(views);
	}

	/** What the rules mark: ink is masked (and glass if the config says so), and blood is left as it is. */
	private static BufferedImage markedByRules(SlideReview review, BufferedImage found) {
		int bits = SlideReview.INK | (isTrue(review.filters, "mask_background") ? SlideReview.GLASS : 0);
		var out = new BufferedImage(found.getWidth(), found.getHeight(), BufferedImage.TYPE_BYTE_GRAY);
		for (int y = 0; y < out.getHeight(); y++) {
			for (int x = 0; x < out.getWidth(); x++) {
				int here = found.getRaster().getSample(x, y, 0);
				out.getRaster().setSample(x, y, 0, (here & bits) != 0 ? Corrections.MASKED
						: (here & SlideReview.RBC) != 0 ? Corrections.BLOOD : 0);
			}
		}
		return out;
	}

	/** Share of the tile that is tissue: not glass, and with marks also not masked. Blood counts as tissue. */
	static double tissueShare(BufferedImage found, BufferedImage marks) {
		int n = 0;
		for (int y = 0; y < found.getHeight(); y++) {
			for (int x = 0; x < found.getWidth(); x++) {
				if ((found.getRaster().getSample(x, y, 0) & SlideReview.GLASS) == 0
						&& (marks == null || marks.getRaster().getSample(x, y, 0) != Corrections.MASKED))
					n++;
			}
		}
		return n / (double)(found.getWidth() * found.getHeight());
	}

	private void installDrawing() {
		canvas.addEventHandler(MouseEvent.MOUSE_PRESSED, e -> {
			var tool = selectedTool();
			lastX = e.getX();
			lastY = e.getY();
			panning = !drawing && (tool == Tool.MOVE || e.getButton() == MouseButton.MIDDLE || e.isShortcutDown());
			moveCursor(e);
			if (panning || drawing || corrections == null || loaded == null || loaded.mask == null || showRaw)
				return;
			mine.set(true);
			undo.push(copy(loaded.mask));
			if (undo.size() > 30)
				undo.removeLast();
			drawValue = tool == Tool.ERASE || e.getButton() == MouseButton.SECONDARY ? 0 : mark();
			drawing = true;
			outlined = true;
			stroke(e);
		});
		canvas.addEventHandler(MouseEvent.MOUSE_DRAGGED, e -> {
			moveCursor(e);
			if (drawing) {
				stroke(e);
			} else if (panning && loaded != null) {
				view(viewX - (e.getX() - lastX) / (VIEW * zoom), viewY - (e.getY() - lastY) / (VIEW * zoom));
				lastX = e.getX();
				lastY = e.getY();
			}
		});
		canvas.addEventHandler(MouseEvent.MOUSE_RELEASED, e -> {
			panning = false;
			moveCursor(e);
			if (!drawing)
				return;
			drawing = false;
			saveMask();
			refresh();
		});
		canvas.addEventHandler(MouseEvent.MOUSE_MOVED, this::moveCursor);
		canvas.addEventHandler(MouseEvent.MOUSE_EXITED, e -> cursor.setVisible(false));
		canvas.addEventHandler(ScrollEvent.SCROLL, e -> {
			double delta = e.getDeltaY();
			if (e.isShortcutDown() && delta != 0 && selectedTool() != Tool.MOVE) {
				var slider = selectedTool() == Tool.WAND ? wand : brush;
				slider.setValue(slider.getValue() * (delta > 0 ? 1.15 : 1 / 1.15));
			} else if (delta != 0) {
				// One step of a mouse wheel is 40
				zoomBy(Math.exp(delta / 120), e.getX(), e.getY());
			}
			e.consume();
		});
	}

	private int mark() {
		return blood.isSelected() ? Corrections.BLOOD : Corrections.MASKED;
	}

	private void moveCursor(MouseEvent e) {
		if (panning || selectedTool() == Tool.MOVE) {
			cursor.setVisible(false);
			canvas.setCursor(panning ? Cursor.CLOSED_HAND : Cursor.OPEN_HAND);
			return;
		}
		boolean canDraw = maskTools.isVisible() && !showRaw;
		cursor.setVisible(canDraw);
		canvas.setCursor(!canDraw ? Cursor.DEFAULT : selectedTool() == Tool.WAND ? Cursor.CROSSHAIR : Cursor.NONE);
		cursor.setCenterX(e.getX());
		cursor.setCenterY(e.getY());
	}

	/** Draw from the last position to this one. */
	private void stroke(MouseEvent e) {
		double left = viewX * VIEW * zoom;
		double top = viewY * VIEW * zoom;
		if (selectedTool() == Tool.WAND) {
			if (wandImage == null)
				wandImage = new Wand(loaded.raw);
			double scale = SIZE / (VIEW * zoom);
			// Often enough that a fast drag leaves no gaps
			int steps = 1 + (int)(Math.hypot(e.getX() - lastX, e.getY() - lastY) / 10);
			for (int i = 1; i <= steps; i++) {
				double x = lastX + (e.getX() - lastX) * i / steps;
				double y = lastY + (e.getY() - lastY) * i / steps;
				wandImage.select((left + x) * scale, (top + y) * scale, wand.getValue() * scale, loaded.mask, drawValue);
			}
		} else {
			double scale = loaded.mask.getWidth() / (VIEW * zoom);
			paintLine(loaded.mask, (left + lastX) * scale, (top + lastY) * scale, (left + e.getX()) * scale, (top + e.getY()) * scale,
					brush.getValue() * scale, drawValue);
		}
		lastX = e.getX();
		lastY = e.getY();
		refreshLarge();
	}

	/** Set every pixel on the line or within a radius of it to a value. */
	static void paintLine(BufferedImage mask, double x0, double y0, double x1, double y1, double radius, int value) {
		double dx = x1 - x0;
		double dy = y1 - y0;
		double length = dx * dx + dy * dy;
		int top = (int)Math.max(0, Math.min(y0, y1) - radius);
		int bottom = (int)Math.min(mask.getHeight() - 1, Math.max(y0, y1) + radius);
		int left = (int)Math.max(0, Math.min(x0, x1) - radius);
		int right = (int)Math.min(mask.getWidth() - 1, Math.max(x0, x1) + radius);
		for (int y = top; y <= bottom; y++) {
			for (int x = left; x <= right; x++) {
				double px = x + 0.5 - x0;
				double py = y + 0.5 - y0;
				double t = length == 0 ? 0 : Math.clamp((px * dx + py * dy) / length, 0, 1);
				if (Math.hypot(px - t * dx, py - t * dy) <= radius)
					mask.getRaster().setSample(x, y, 0, value);
			}
		}
		// A thin line can pass between the centres of pixels
		int steps = 1 + (int)(2 * Math.sqrt(length));
		for (int i = 0; i <= steps; i++) {
			int x = (int)Math.floor(x0 + dx * i / steps);
			int y = (int)Math.floor(y0 + dy * i / steps);
			if (x >= 0 && y >= 0 && x < mask.getWidth() && y < mask.getHeight())
				mask.getRaster().setSample(x, y, 0, value);
		}
	}

	private void undo() {
		if (loaded == null || undo.isEmpty() || drawing || !mine.get())
			return;
		loaded.mask = undo.pop();
		outlined = true;
		saveMask();
		refresh();
	}

	private void resetMask() {
		if (loaded == null || loaded.mask == null)
			return;
		undo.push(copy(loaded.mask));
		loaded.mask = copy(loaded.rules);
		outlined = true;
		store(null);
		refresh();
	}

	/** Save the marks as they are, changed or not, and go on. Without marks (an empty tile), just go on. */
	private void done() {
		if (current == null || drawing || loaded == null)
			return;
		if (!maskTools.isVisible())
			owner.step(1);
		else if (saveMask())
			owner.done();
	}

	private boolean saveMask() {
		return loaded != null && loaded.mask != null && store(loaded.mask);
	}

	private boolean store(BufferedImage mask) {
		try {
			corrections.setMask(current, mask);
		} catch (IOException e) {
			logger.error("Could not save the mask", e);
			details.setText("THE MASK WAS NOT SAVED: " + e.getMessage());
			return false;
		}
		describe();
		owner.saved();
		return true;
	}

	private static BufferedImage copy(BufferedImage mask) {
		var out = new BufferedImage(mask.getWidth(), mask.getHeight(), BufferedImage.TYPE_BYTE_GRAY);
		out.getRaster().setRect(mask.getRaster());
		return out;
	}

	private static BufferedImage readRaw(SlideReview review, ImageServer<BufferedImage> server, ReviewTile tile, int size)
			throws IOException {
		int w = Math.min(review.tilePx, server.getWidth() - tile.x());
		int h = Math.min(review.tilePx, server.getHeight() - tile.y());
		double downsample = Math.max(1, review.tilePx / (double)size);
		var region = server.readRegion(RegionRequest.createInstance(server.getPath(), downsample, tile.x(), tile.y(), w, h));
		var out = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
		var g = out.createGraphics();
		g.setColor(java.awt.Color.WHITE);
		g.fillRect(0, 0, size, size);
		double scale = size / (double)review.tilePx;
		g.drawImage(region, 0, 0, (int)Math.round(w * scale), (int)Math.round(h * scale), null);
		g.dispose();
		return out;
	}

	/**
	 * The final tile as the user's marks would make it. The stain is not estimated again: only pixels with another
	 * mark than the rules' change.
	 *
	 * @param finalTile the final tile of the rules
	 * @param raw the raw tile, of the same size
	 */
	static BufferedImage corrected(SlideReview review, ReviewTile tile, BufferedImage finalTile, BufferedImage raw,
			BufferedImage rules, BufferedImage marks) {
		var rbc = review.stain.get("rbc");
		boolean rawBlood = rbc != null && !rbc.isJsonNull() && rbc.getAsString().equals("raw");
		var recolour = tile.value("normalised") == 1 ? review.recolour : null;
		int w = finalTile.getWidth();
		int h = finalTile.getHeight();
		var out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < h; y++) {
			for (int x = 0; x < w; x++) {
				int was = rules.getRaster().getSample(x * rules.getWidth() / w, y * rules.getHeight() / h, 0);
				int is = marks.getRaster().getSample(x * marks.getWidth() / w, y * marks.getHeight() / h, 0);
				if (!rawBlood) {
					// Blood is treated like the rest
					was = was == Corrections.BLOOD ? 0 : was;
					is = is == Corrections.BLOOD ? 0 : is;
				}
				out.setRGB(x, y, was == is ? finalTile.getRGB(x, y) : is == Corrections.MASKED ? 0xFFFFFF
						: is == Corrections.BLOOD || recolour == null ? raw.getRGB(x, y) : recolour(raw.getRGB(x, y), recolour));
			}
		}
		return out;
	}

	/** The same as STAMP's SlideMacenko: a matrix on the optical densities. */
	static int recolour(int rgb, double[][] matrix) {
		var density = new double[3];
		for (int c = 0; c < 3; c++)
			density[c] = -Math.log(((rgb >> 16 - 8 * c & 0xFF) + 1) / 240.0);
		int out = 0;
		for (var row : matrix) {
			double d = row[0] * density[0] + row[1] * density[1] + row[2] * density[2];
			out = out << 8 | (int)Math.min(255, 240 * Math.exp(-d));
		}
		return out;
	}

	/** The final tile with the user's marks, or null if there are none. Safe to call from any thread. */
	static BufferedImage readCorrected(SlideReview review, ImageServer<BufferedImage> server, ReviewTile tile,
			Corrections corrections) throws IOException {
		var marks = corrections.readMask(tile);
		if (marks == null)
			return null;
		var finalTile = review.readFinal(tile);
		return corrected(review, tile, finalTile, scale(readRaw(review, server, tile, SIZE), finalTile.getWidth()),
				markedByRules(review, review.readMask(tile)), marks);
	}

	static BufferedImage scale(BufferedImage img, int size) {
		var out = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
		var g = out.createGraphics();
		g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
				java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		g.drawImage(img, 0, 0, size, size, null);
		g.dispose();
		return out;
	}

	private static int maskAt(BufferedImage mask, int x, int y) {
		return mask.getRaster().getSample(x * mask.getWidth() / SIZE, y * mask.getHeight() / SIZE, 0);
	}

	/** The raw tile with the marks and the glass tinted. */
	static BufferedImage highlight(BufferedImage raw, BufferedImage found, BufferedImage mask) {
		var out = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < SIZE; y++) {
			for (int x = 0; x < SIZE; x++) {
				int rgb = raw.getRGB(x, y);
				int mark = maskAt(mask, x, y);
				int color = mark == Corrections.BLOOD ? RBC_COLOR : MASK_COLOR;
				if (mark != 0)
					// A light tint keeps the tissue visible; the outline shows where the mark ends
					rgb = isEdge(mask, x, y, mark) ? color : blend(rgb, blend(rgb, color));
				else if ((maskAt(found, x, y) & SlideReview.GLASS) != 0)
					rgb = blend(rgb, GLASS_COLOR);
				out.setRGB(x, y, rgb);
			}
		}
		return out;
	}

	/** Whether a pixel is within 2 pixels of one with another mark. */
	private static boolean isEdge(BufferedImage mask, int x, int y, int mark) {
		return x > 1 && maskAt(mask, x - 2, y) != mark || x < SIZE - 2 && maskAt(mask, x + 2, y) != mark
				|| y > 1 && maskAt(mask, x, y - 2) != mark || y < SIZE - 2 && maskAt(mask, x, y + 2) != mark;
	}

	private static int blend(int a, int b) {
		return ((a & 0xFEFEFE) >> 1) + ((b & 0xFEFEFE) >> 1);
	}

	static BufferedImage whiteOut(BufferedImage raw, BufferedImage mask) {
		var out = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < SIZE; y++) {
			for (int x = 0; x < SIZE; x++)
				out.setRGB(x, y, maskAt(mask, x, y) == Corrections.MASKED ? 0xFFFFFF : raw.getRGB(x, y));
		}
		return out;
	}

	static BufferedImage difference(BufferedImage a, BufferedImage b) {
		var out = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < SIZE; y++) {
			for (int x = 0; x < SIZE; x++) {
				int p = a.getRGB(x, y);
				int q = b.getRGB(x, y);
				int sum = 0;
				for (int shift = 0; shift <= 16; shift += 8)
					sum += Math.abs((p >> shift & 0xFF) - (q >> shift & 0xFF));
				int v = Math.min(255, sum);
				out.setRGB(x, y, v << 16 | v << 8 | v);
			}
		}
		return out;
	}

	private static boolean isTrue(JsonObject object, String name) {
		return object.has(name) && !object.get(name).isJsonNull() && object.get(name).getAsBoolean();
	}

	/** What was done to the tile, in words, then the measurements behind the decision. */
	static String describe(SlideReview review, ReviewTile tile) {
		if (!tile.hasImage())
			return "Dropped before any image was made: " + tile.status() + ".";
		var lines = new ArrayList<String>();
		lines.add(tile.status().equals("kept") ? "Kept." : "Dropped: " + tile.status() + ".");
		if (tile.value("ink") > 0)
			lines.add("Ink set to white: " + percent(tile.value("ink")) + " of the tile.");
		else
			lines.add("No ink found.");
		if (tile.value("normalised") == 1) {
			lines.add(String.format(Locale.ROOT, "Stain normalised: colours moved by %.0f of 255 on average.",
					tile.value("colour_change")));
			var rbc = review.stain.get("rbc");
			if (tile.value("rbc") > 0 && rbc != null && !rbc.isJsonNull() && rbc.getAsString().equals("raw"))
				lines.add("Red blood cells left as they were: " + percent(tile.value("rbc")) + " of the tile.");
		} else {
			lines.add("Not stain normalised.");
		}
		lines.add("Glass: " + percent(tile.value("glass")) + ". White in the final tile: "
				+ percent(tile.value("white")) + limit(review.filters, "max_white", "dropped from", true) + ".");
		var v = tile.values();
		var quality = review.filters.has("tile_quality") && review.filters.get("tile_quality").isJsonObject()
				? review.filters.getAsJsonObject("tile_quality") : new JsonObject();
		if (v.containsKey("tissue"))
			lines.add("Tissue after masking: " + percent(v.get("tissue"))
					+ limit(review.filters, "min_tissue_after_masking", "at least", true) + ".");
		if (v.containsKey("he_fraction"))
			lines.add("H&E colour: " + percent(v.get("he_fraction"))
					+ limit(review.filters, "min_he_fraction", "at least", true) + ".");
		if (v.containsKey("black"))
			lines.add("Black: " + percent(v.get("black")) + limit(quality, "max_black", "at most", true) + ".");
		if (v.containsKey("texture"))
			lines.add(String.format(Locale.ROOT, "Sharpness: %.1f", v.get("texture"))
					+ limit(quality, "min_texture", "at least", false) + ".");
		if (v.containsKey("flat"))
			lines.add("Flat colour: " + percent(v.get("flat")) + limit(quality, "max_flat", "at most", true) + ".");
		if (v.containsKey("white_point"))
			lines.add(String.format(Locale.ROOT, "Brightest areas: %.0f", v.get("white_point"))
					+ limit(quality, "min_white_point", "at least", false) + ".");
		if (v.containsKey("blue_ink"))
			lines.add("Blue ink: " + percent(v.get("blue_ink")) + limit(quality, "max_blue_ink", "at most", true) + ".");
		return String.join("\n", lines);
	}

	private static String percent(double share) {
		return String.format(Locale.ROOT, "%.1f%%", 100 * share);
	}

	private static String limit(JsonObject settings, String name, String word, boolean share) {
		if (!settings.has(name) || settings.get(name).isJsonNull())
			return "";
		double value = settings.get(name).getAsDouble();
		return " (" + word + " " + (share ? percent(value) : String.format(Locale.ROOT, "%.1f", value)) + ")";
	}

}
