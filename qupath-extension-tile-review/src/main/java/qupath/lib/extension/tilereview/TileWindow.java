package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;

import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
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
import javafx.stage.Stage;
import javafx.stage.Window;
import qupath.lib.common.ThreadTools;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.regions.RegionRequest;

/**
 * Shows one tile large, to answer what should happen to it and to draw its mask, with every step of
 * preprocessing below it. It stays open: clicking another tile updates it.
 */
class TileWindow {

	private static final Logger logger = LoggerFactory.getLogger(TileWindow.class);

	private static final int SIZE = 448;
	/** Size of the large picture on screen. */
	private static final double VIEW = 600;
	private static final double PREVIEW = 112;
	private static final double SIDE = 330;
	private static final int MASK_COLOR = 0xFFE000;
	private static final int RBC_COLOR = 0x00E050;
	private static final int GLASS_COLOR = 0x30A0FF;

	/**
	 * The only reasons to drop a tile, on the keys 1 to 3. Anything in it that isn't tissue (ink, folds, debris) is
	 * masked instead, and blood is kept.
	 */
	private static final List<String> REASONS = List.of("too little tissue", "too little tissue after masking",
			"blurred");

	private enum Tool {
		DRAW, ERASE, PICK
	}

	/** The pictures below the large one. The first is the one to draw on. */
	private enum Step {
		MASK("Tile and marks"), FOUND("Rules, with glass"), MASKED("After masking"), FINAL("Final"),
		CHANGE("Colour change");

		private final String label;

		Step(String label) {
			this.label = label;
		}
	}

	/** What the pictures of a tile are made from. All but raw are null if the tile has no image. */
	private static class Loaded {
		BufferedImage raw;
		/** What preprocessing found: ink, blood and glass. */
		BufferedImage found;
		/** The marks ({@link Corrections#MASKED}, {@link Corrections#BLOOD}): the user's if there are any, otherwise the rules'. */
		BufferedImage mask;
		BufferedImage finalTile;
	}

	/** What the window asks of its owner. */
	interface Owner {

		/** Go to the next (1) or previous (-1) tile. */
		void step(int direction);

		/** Set the answer for the tile shown, or remove it with null. */
		void answer(Corrections.Answer answer, boolean goOn);

		/** Return to the tile answered last. */
		void back();

		/** The user closed the window. */
		void closed();
	}

	private final Owner owner;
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
	private final VBox answers = new VBox(8);
	private final Map<Button, Corrections.Answer> answerButtons = new LinkedHashMap<>();
	private final VBox maskTools = new VBox(8);
	private final ToggleGroup tools = new ToggleGroup();
	private final Label sizeLabel = new Label("Size");
	private final ToggleButton nonTissue = new ToggleButton("Not tissue  (N)");
	private final ToggleButton blood = new ToggleButton("Blood  (R)");
	private final Label tissue = new Label();
	private final Label help = new Label();
	private final Slider brush = new Slider(2, 80, 16);
	private final Slider reach = new Slider(10, 150, 60);
	private final CheckBox goOn = new CheckBox("Go to the next tile after an answer");

	/** The latest tile asked for. Results for an earlier one are thrown away. */
	private volatile ReviewTile current;
	private SlideReview review;
	/** Null if corrections can't be kept. */
	private Corrections corrections;
	private Loaded loaded;
	/** True while the rules' decision is hidden. */
	private boolean blind;
	private Step shown = Step.MASK;
	private boolean showRaw;
	private boolean drawing;
	private final ArrayDeque<BufferedImage> undo = new ArrayDeque<>();
	private double lastX;
	private double lastY;
	/** While an area is being picked: the tile at the size of the mask, where it started, and the mark. */
	private BufferedImage pickFrom;
	private double pickX;
	private double pickY;
	private int pickValue;

	TileWindow(Window window, Owner owner) {
		this.owner = owner;

		title.setStyle("-fx-font-weight: bold; -fx-font-size: 1.2em;");
		var gap = new Region();
		HBox.setHgrow(gap, Priority.ALWAYS);
		last.setStyle("-fx-text-fill: derive(-fx-text-base-color, 30%);");
		var top = new HBox(10, button("\u25C0 Previous", "Left arrow", () -> owner.step(-1)),
				button("Next \u25B6", "Right arrow", () -> owner.step(1)), title, gap, last);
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
		installDrawing();
		var left = new VBox(8, canvas, previews);
		left.setPadding(new Insets(0, 10, 10, 10));

		details.setWrapText(true);
		buildAnswers();
		buildMaskTools();
		for (var node : List.of(answers, maskTools))
			node.managedProperty().bind(node.visibleProperty());
		var side = new VBox(12, decision, answers, maskTools, new Separator(), details);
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
		var scene = new Scene(root, VIEW + SIDE + 60, VIEW + PREVIEW + 100);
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

	private static Label heading(String text) {
		var label = new Label(text);
		label.setStyle("-fx-font-weight: bold;");
		return label;
	}

	private void buildAnswers() {
		var keep = answerButton("Keep  (K)", new Corrections.Answer(Corrections.Verdict.KEEP, null));
		keep.setPrefHeight(44);
		var buttons = new VBox(6, keep);
		for (int i = 0; i < REASONS.size(); i++) {
			var button = answerButton("Drop: " + REASONS.get(i) + "  (" + (i + 1) + ")",
					new Corrections.Answer(Corrections.Verdict.DROP, REASONS.get(i)));
			button.setPrefHeight(32);
			buttons.getChildren().add(button);
		}
		buttons.getChildren().add(answerButton("Unsure  (U)", new Corrections.Answer(Corrections.Verdict.UNSURE, null)));
		goOn.setSelected(true);
		goOn.setFocusTraversable(false);
		answers.getChildren().setAll(heading("What should happen to this tile?"), buttons, goOn);
	}

	private Button answerButton(String text, Corrections.Answer answer) {
		var button = button(text, "Click again to remove the answer", () -> {});
		button.setOnAction(e -> give(answer.equals(corrections.get(current)) ? null : answer));
		button.setMaxWidth(Double.MAX_VALUE);
		answerButtons.put(button, answer);
		return button;
	}

	private void give(Corrections.Answer answer) {
		if (corrections != null && current != null && !drawing)
			owner.answer(answer, goOn.isSelected());
	}

	private void buildMaskTools() {
		var row = new HBox(6, tool("Draw  (B)", Tool.DRAW), tool("Erase  (E)", Tool.ERASE),
				tool("Pick area  (A)", Tool.PICK));
		tools.selectedToggleProperty().addListener((v, o, n) -> {
			if (n != null)
				show(Step.MASK);
			updateSize();
			canvas.setCursor(selectedTool() == Tool.PICK ? Cursor.CROSSHAIR
					: n == null ? Cursor.DEFAULT : Cursor.NONE);
			cursor.setVisible(false);
		});
		for (var slider : List.of(brush, reach)) {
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
		cursor.radiusProperty().bind(brush.valueProperty());
		updateSize();
		var size = new HBox(8, sizeLabel, brush, reach);
		size.setAlignment(Pos.CENTER_LEFT);
		help.setWrapText(true);
		maskTools.getChildren().setAll(new Separator(), heading("Is everything marked that should be?"), tissue, new HBox(6, nonTissue, blood), row, size, help,
				new HBox(6, button("Undo", "Ctrl+Z", this::undo),
						button("Reset", "Back to what the rules marked", this::resetMask),
						button("Marks are right  (M)", "Confirm the marks without changing them", this::saveMask)));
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

	/** Choose a tool, or put it away if it was chosen already. */
	private void choose(Tool tool) {
		if (!maskTools.isVisible())
			return;
		var toggle = tools.getToggles().stream().filter(t -> t.getUserData() == tool).findFirst().orElseThrow();
		tools.selectToggle(toggle.isSelected() ? null : toggle);
	}

	private void updateSize() {
		boolean pick = selectedTool() == Tool.PICK;
		sizeLabel.setText(pick ? "Colour range" : "Brush size");
		help.setText(selectedTool() == null ? "Choose a tool to change it. Hold Space to see the raw tile."
				: pick ? "Click to mark an area of one colour. Hold and drag to take in more. Right button erases."
				: "Scroll to change the size. Right button erases.");
		reach.setVisible(pick);
		brush.setVisible(!pick);
	}

	private void keyPressed(KeyEvent e) {
		var code = e.getCode();
		if (e.isShortcutDown()) {
			if (code != KeyCode.Z)
				return;
			undo();
		} else {
			switch (code) {
				case LEFT -> owner.step(-1);
				case RIGHT -> owner.step(1);
				case BACK_SPACE -> owner.back();
				case ESCAPE -> {
					stage.close();
					owner.closed();
				}
				case SPACE -> setShowRaw(true);
				case K -> give(new Corrections.Answer(Corrections.Verdict.KEEP, null));
				case U -> give(new Corrections.Answer(Corrections.Verdict.UNSURE, null));
				case N -> nonTissue.setSelected(true);
				case R -> blood.setSelected(true);
				case B -> choose(Tool.DRAW);
				case E -> choose(Tool.ERASE);
				case A -> choose(Tool.PICK);
				case M -> {
					if (maskTools.isVisible())
						saveMask();
				}
				default -> {
					int digit = code.isDigitKey() && !code.getChar().isEmpty() ? code.getChar().charAt(0) - '1' : -1;
					if (digit < 0 || digit >= REASONS.size())
						return;
					give(new Corrections.Answer(Corrections.Verdict.DROP, REASONS.get(digit)));
				}
			}
		}
		e.consume();
	}

	void hide() {
		current = null;
		stage.hide();
	}

	/** Say which tile was answered last, so a slip is noticed. */
	void setLast(String text) {
		last.setText(text);
	}

	/**
	 * @param corrections where to keep the user's corrections, or null if they can't be kept
	 * @param blind show only the raw tile, not what the rules decided
	 */
	void show(SlideReview review, ImageServer<BufferedImage> server, ReviewTile tile, Corrections corrections,
			boolean blind) {
		current = tile;
		loaded = null;
		drawing = false;
		pickFrom = null;
		undo.clear();
		this.review = review;
		this.corrections = corrections;
		this.blind = blind;
		shown = Step.MASK;
		title.setText(blind ? "Random check" : "Column " + tile.col() + ", row " + tile.row());
		describe();
		if (!stage.isShowing())
			stage.show();
		pool.execute(() -> {
			if (current != tile)
				return;
			var result = new Loaded();
			String error = null;
			try {
				result.raw = readRaw(review, server, tile);
				if (tile.hasImage() && !blind) {
					result.finalTile = review.readFinal(tile);
					result.found = review.readMask(tile);
					result.mask = corrections == null ? null : corrections.readMask(tile);
					if (result.mask == null || result.mask.getWidth() != result.found.getWidth()
							|| result.mask.getHeight() != result.found.getHeight())
						result.mask = markedByRules(review, result.found);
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
				if (!maskTools.isVisible())
					canvas.setCursor(Cursor.DEFAULT);
				refresh();
			});
		});
	}

	/** Update the texts and buttons, e.g. after a new answer. */
	void describe() {
		if (current == null)
			return;
		if (blind) {
			decision.setText("The rules' decision is hidden until you answer.");
			// Every property is set, or the colour of the last tile's result would stay
			decision.setStyle("-fx-font-style: italic; -fx-font-size: 1em; -fx-padding: 4 0 4 0; "
					+ "-fx-text-fill: -fx-text-base-color; -fx-background-color: transparent;");
		} else {
			var color = StatusColors.get(current.status());
			decision.setText("Rules: " + current.status());
			decision.setStyle(String.format(Locale.ROOT, "-fx-font-weight: bold; -fx-font-size: 1.15em; "
					+ "-fx-padding: 4 10 4 10; -fx-background-radius: 4; -fx-text-fill: white; "
					+ "-fx-background-color: rgb(%d,%d,%d);", color.getRed(), color.getGreen(), color.getBlue()));
		}
		answers.setVisible(corrections != null);
		var given = corrections == null ? null : corrections.get(current);
		answerButtons.forEach((button, answer) -> {
			boolean on = answer.equals(given);
			var color = switch (answer.verdict()) {
				case KEEP -> "#00875f";
				case DROP -> "#c02030";
				case UNSURE -> "#606060";
			};
			boolean main = answer.verdict() != Corrections.Verdict.UNSURE;
			var size = answer.verdict() == Corrections.Verdict.KEEP ? "-fx-font-size: 1.2em; -fx-font-weight: bold;" : "";
			button.setStyle(size + (on ? "-fx-base: " + color + "; -fx-text-fill: white;"
					: main ? "-fx-text-fill: " + color + ";" : ""));
		});
		if (blind) {
			details.setText("");
			return;
		}
		var text = describe(review, current);
		if (corrections != null && corrections.hasMask(current))
			text = "\u2713 You corrected or confirmed these marks.\n" + text;
		details.setText(text);
	}

	private void show(Step step) {
		shown = step;
		if (loaded != null)
			refresh();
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
			case MASK -> highlight(loaded.raw, null, loaded.mask);
			case FOUND -> highlight(loaded.raw, loaded.found, markedByRules(review, loaded.found));
			case MASKED -> whiteOut(loaded.raw, loaded.mask);
			case FINAL -> scale(loaded.finalTile, SIZE);
			// At the size of the final tile, or the lost detail would hide the change of colour
			case CHANGE -> difference(scale(scale(whiteOut(loaded.raw, loaded.mask), loaded.finalTile.getWidth()), SIZE),
					scale(loaded.finalTile, SIZE));
		};
	}

	private void refreshLarge() {
		if (loaded != null)
			large.setImage(SwingFXUtils.toFXImage(showRaw ? loaded.raw : picture(shown), null));
	}

	/** Draw every picture again from what is loaded. */
	private void refresh() {
		if (loaded.mask != null)
			tissue.setText("Tissue: " + percent(tissueShare(loaded.found, null)) + " before masking, "
					+ percent(tissueShare(loaded.found, loaded.mask)) + " after");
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
				box.setOnMousePressed(e -> {
					if (step != Step.MASK)
						tools.selectToggle(null);
					show(step);
				});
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
			if (tool == null || loaded == null || loaded.mask == null || showRaw)
				return;
			undo.push(copy(loaded.mask));
			if (undo.size() > 30)
				undo.removeLast();
			int value = tool == Tool.ERASE || e.getButton() == MouseButton.SECONDARY ? 0 : mark();
			drawing = true;
			if (tool == Tool.PICK) {
				pickX = e.getX();
				pickY = e.getY();
				pickValue = value;
				pickFrom = scale(loaded.raw, loaded.mask.getWidth());
				pick(e);
				return;
			}
			lastX = e.getX();
			lastY = e.getY();
			stroke(e);
		});
		canvas.addEventHandler(MouseEvent.MOUSE_DRAGGED, e -> {
			moveCursor(e);
			if (drawing && pickFrom != null)
				pick(e);
			else if (drawing)
				stroke(e);
		});
		canvas.addEventHandler(MouseEvent.MOUSE_RELEASED, e -> {
			if (!drawing)
				return;
			drawing = false;
			pickFrom = null;
			saveMask();
			refresh();
		});
		canvas.addEventHandler(MouseEvent.MOUSE_MOVED, this::moveCursor);
		canvas.addEventHandler(MouseEvent.MOUSE_EXITED, e -> cursor.setVisible(false));
		canvas.addEventHandler(ScrollEvent.SCROLL, e -> {
			var slider = selectedTool() == Tool.PICK ? reach : brush;
			slider.setValue(slider.getValue() * (e.getDeltaY() > 0 ? 1.15 : 1 / 1.15));
			e.consume();
		});
	}

	/** Pick the area around where the button went down. The further the mouse is dragged, the more colours join. */
	private void pick(MouseEvent e) {
		double range = reach.getValue() + Math.hypot(e.getX() - pickX, e.getY() - pickY) / 2;
		double scale = loaded.mask.getWidth() / VIEW;
		loaded.mask = copy(undo.peek());
		pickArea(pickFrom, loaded.mask, (int)(pickX * scale), (int)(pickY * scale), range, pickValue);
		refreshLarge();
	}

	private int mark() {
		return blood.isSelected() ? Corrections.BLOOD : Corrections.MASKED;
	}

	private void moveCursor(MouseEvent e) {
		var tool = selectedTool();
		cursor.setVisible(maskTools.isVisible() && (tool == Tool.DRAW || tool == Tool.ERASE));
		cursor.setCenterX(e.getX());
		cursor.setCenterY(e.getY());
	}

	/** Draw from the last position to this one. */
	private void stroke(MouseEvent e) {
		int value = selectedTool() == Tool.ERASE || e.isSecondaryButtonDown() ? 0 : mark();
		double scale = loaded.mask.getWidth() / VIEW;
		paintLine(loaded.mask, lastX * scale, lastY * scale, e.getX() * scale, e.getY() * scale,
				brush.getValue() * scale, value);
		lastX = e.getX();
		lastY = e.getY();
		refreshLarge();
	}

	/** Set every pixel within a radius of the line to a value. */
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
	}

	/**
	 * Set the connected area around a pixel that has about the same colour, plus 2 pixels around it for the
	 * blended edge.
	 *
	 * @param range how far a colour may be from that of the pixel (distance in RGB)
	 */
	static void pickArea(BufferedImage raw, BufferedImage mask, int startX, int startY, double range, int value) {
		int w = mask.getWidth();
		int h = mask.getHeight();
		if (startX < 0 || startY < 0 || startX >= w || startY >= h)
			return;
		int seed = raw.getRGB(startX, startY);
		var seen = new boolean[w * h];
		var queue = new ArrayDeque<Integer>();
		queue.add(startY * w + startX);
		seen[startY * w + startX] = true;
		while (!queue.isEmpty()) {
			int at = queue.remove();
			int x = at % w;
			int y = at / w;
			for (int dy = -2; dy <= 2; dy++) {
				for (int dx = -2; dx <= 2; dx++) {
					if (x + dx >= 0 && y + dy >= 0 && x + dx < w && y + dy < h)
						mask.getRaster().setSample(x + dx, y + dy, 0, value);
				}
			}
			int[] next = {x > 0 ? at - 1 : -1, x < w - 1 ? at + 1 : -1, y > 0 ? at - w : -1, y < h - 1 ? at + w : -1};
			for (int n : next) {
				if (n >= 0 && !seen[n] && distance(raw.getRGB(n % w, n / w), seed) <= range) {
					seen[n] = true;
					queue.add(n);
				}
			}
		}
	}

	private static double distance(int a, int b) {
		int dr = (a >> 16 & 0xFF) - (b >> 16 & 0xFF);
		int dg = (a >> 8 & 0xFF) - (b >> 8 & 0xFF);
		int db = (a & 0xFF) - (b & 0xFF);
		return Math.sqrt(dr * dr + dg * dg + db * db);
	}

	private void undo() {
		if (loaded == null || undo.isEmpty() || drawing)
			return;
		loaded.mask = undo.pop();
		saveMask();
		refresh();
	}

	private void resetMask() {
		if (loaded == null || loaded.mask == null)
			return;
		undo.push(copy(loaded.mask));
		loaded.mask = markedByRules(review, loaded.found);
		store(null);
		refresh();
	}

	private void saveMask() {
		if (loaded != null && loaded.mask != null)
			store(loaded.mask);
	}

	private void store(BufferedImage mask) {
		try {
			corrections.setMask(current, mask);
			describe();
		} catch (IOException e) {
			logger.error("Could not save the mask", e);
			details.setText("THE MASK WAS NOT SAVED: " + e.getMessage());
		}
	}

	private static BufferedImage copy(BufferedImage mask) {
		var out = new BufferedImage(mask.getWidth(), mask.getHeight(), BufferedImage.TYPE_BYTE_GRAY);
		out.getRaster().setRect(mask.getRaster());
		return out;
	}

	private static BufferedImage readRaw(SlideReview review, ImageServer<BufferedImage> server, ReviewTile tile)
			throws IOException {
		int w = Math.min(review.tilePx, server.getWidth() - tile.x());
		int h = Math.min(review.tilePx, server.getHeight() - tile.y());
		double downsample = Math.max(1, review.tilePx / (double)SIZE);
		var region = server.readRegion(RegionRequest.createInstance(server.getPath(), downsample, tile.x(), tile.y(), w, h));
		var out = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
		var g = out.createGraphics();
		g.setColor(java.awt.Color.WHITE);
		g.fillRect(0, 0, SIZE, SIZE);
		double scale = SIZE / (double)review.tilePx;
		g.drawImage(region, 0, 0, (int)Math.round(w * scale), (int)Math.round(h * scale), null);
		g.dispose();
		return out;
	}

	private static BufferedImage scale(BufferedImage img, int size) {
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

	/** The raw tile with the marks tinted and, unless found is null, glass too. */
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
				else if (found != null && (maskAt(found, x, y) & SlideReview.GLASS) != 0)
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
