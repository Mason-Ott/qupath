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
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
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
	/** Size of a picture of one layer, below the large one. */
	private static final int THUMB = 128;
	private static final double MAX_ZOOM = 16;
	/** Pixels of the marks at least this large on screen get a grid. */
	private static final double GRID_PX = 8;
	private static final double SIDE = 400;
	/** Masked parts are drawn with stripes of this colour, darker at the edge. */
	private static final int MASK_EDGE = 0x2B323B;
	private static final String CAPTION_STYLE = "-fx-text-fill: white; -fx-background-color: rgba(20,20,20,0.75); "
			+ "-fx-padding: 4 9 4 9; -fx-background-radius: 10; -fx-font-weight: bold;";
	private static final String OK = "#1e9e62";
	private static final String FAILED = "#d64545";

	private enum Tool {
		WAND, PEN, ERASE, MOVE
	}

	/**
	 * What the tile is made of, as the marks shown say. Tissue and blood are what the model gets. Glass is not
	 * shown: it is the rest of the tile, and masking it made no difference. The colours were
	 * chosen by the user: slate for what is masked, gold for blood, which stands out from H&amp;E.
	 */
	enum Layer {
		TISSUE("Tissue kept", 0xC0709C), BLOOD("Blood", 0xF2B705), MASKED("Masked", 0x46505C), GLASS("Glass", 0x9AA5B1);

		final String label;
		final int color;

		Layer(String label, int color) {
			this.label = label;
			this.color = color;
		}

		/** @param found the bits of {@link SlideReview} */
		static Layer of(int mark, int found) {
			return Corrections.isMasked(mark) ? MASKED : (found & SlideReview.GLASS) != 0 ? GLASS
					: mark == Corrections.BLOOD ? BLOOD : TISSUE;
		}

		String css() {
			if (this == MASKED)
				return "-fx-background-color: linear-gradient(from 0px 0px to 6px 6px, repeat, #46505c 50%, #a9aeb4 50%);";
			return String.format(Locale.ROOT, "-fx-background-color: #%06x;", color);
		}
	}

	/** The colour of a kind of masked mark, so that the kinds can be told apart. */
	static int maskColor(int mark) {
		return switch (mark) {
			case Corrections.BLACK_PEN -> 0xD55E00;
			case Corrections.COLOURED_PEN -> 0x0072B2;
			case Corrections.FOLD -> 0x009E73;
			default -> Layer.MASKED.color;
		};
	}

	/** What the large picture shows. */
	private enum View {
		KEPT("What's kept", "The parts in full colour are what the model gets"),
		LAYER(null, null),
		CURTAIN("Before | after", null),
		RAW("Raw", "The scan as it is"),
		FINAL("Final", "What the model gets"),
		CHANGE("Colour change", "Brighter: the colour changed more");

		/** The text of its button, or null if it has none. */
		private final String label;
		private final String caption;

		View(String label, String caption) {
			this.label = label;
			this.caption = caption;
		}
	}

	/** A view and, for {@link View#LAYER}, its layer. Left and right arrow go through them in this order. */
	private record Shown(View view, Layer layer) {

		static final List<Shown> ALL = List.of(new Shown(View.KEPT, null), new Shown(View.LAYER, Layer.TISSUE),
				new Shown(View.LAYER, Layer.BLOOD), new Shown(View.LAYER, Layer.MASKED),
				new Shown(View.CURTAIN, null), new Shown(View.RAW, null), new Shown(View.FINAL, null),
				new Shown(View.CHANGE, null));
	}

	/**
	 * One measurement the rules can drop a tile for.
	 *
	 * @param fill how much of its gauge the value fills, 0 to 1
	 * @param limitAt where the limit is on the gauge, or null if no limit is set
	 * @param limit the limit in words, such as "≥ 25%", or null
	 * @param passed whether the value is within the limit, or null if no limit is set
	 * @param status the status of a tile dropped for this
	 */
	record Check(String name, String value, double fill, Double limitAt, String limit, Boolean passed, String status) {}

	/** What the pictures of a tile are made from. All but raw are null if the tile has no image. */
	private static class Loaded {
		BufferedImage raw;
		/** The raw tile with every pixel of the slide, for zooming in. */
		BufferedImage full;
		/** What preprocessing found: ink, blood and glass. */
		BufferedImage found;
		/** The marks (see {@link Corrections}): the user's if there are any, otherwise the rules'. */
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
	private final Label reason = new Label();
	/** Whether the user checked the tile, and what the thresholds tried on the slide do. */
	private final Label notes = new Label();
	private final GridPane checks = new GridPane();
	private final Label unlimited = new Label();
	private final FlowPane did = new FlowPane(6, 6);
	private final Label last = new Label();
	/** What went wrong, if anything. */
	private final Label details = new Label();
	private final ImageView large = new ImageView();
	private final Circle cursor = new Circle();
	private final Label caption = new Label();
	private final Label rightCaption = new Label("What the model gets");
	/** The handle of the line between before and after. */
	private final StackPane knob = new StackPane();
	private final Pane canvas = new Pane(large, caption, rightCaption, knob, cursor);
	private final ToggleGroup views = new ToggleGroup();
	/** How the tile is made up, as a bar. */
	private final HBox bar = new HBox(2);
	private final HBox layers = new HBox(8);
	private final VBox maskTools = new VBox(8);
	private final ToggleButton fix = new ToggleButton("Fix the marks\u2026");
	private final ToggleGroup tools = new ToggleGroup();
	private final ToggleButton nonTissue = new ToggleButton("Other  (N)");
	private final ToggleButton blackPen = new ToggleButton("Black pen  (B)");
	private final ToggleButton colouredPen = new ToggleButton("Coloured pen  (C)");
	private final ToggleButton fold = new ToggleButton("Fold  (F)");
	private final ToggleButton blood = new ToggleButton("Blood  (R)");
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
	private Shown shown = Shown.ALL.getFirst();
	/** Where the line between before and after is, as a share of the width. */
	private double split = 0.5;
	private boolean showRaw;
	/** How much the large picture is enlarged, and its top left corner as a fraction of the tile. */
	private double zoom = 1;
	private double viewX;
	private double viewY;
	private boolean panning;
	/** Whether the marks are outlined on a picture that doesn't show them itself: once the user changes them there. */
	private boolean outlined;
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
		var top = new HBox(10, button("\u25C0", "Previous tile (up arrow)", () -> owner.step(-1)),
				button("\u25B6", "Next tile (down arrow)", () -> owner.step(1)), title, gap, last,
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
		buildOverlay();
		canvas.setMinSize(VIEW, VIEW);
		canvas.setMaxSize(VIEW, VIEW);
		canvas.setClip(new Rectangle(VIEW, VIEW));
		installDrawing();
		bar.setMaxWidth(VIEW);
		bar.setMinHeight(14);
		bar.setStyle("-fx-background-color: #e4e4e4; -fx-background-radius: 4;");
		var left = new VBox(10, viewButtons(), canvas, bar, layers);
		left.setPadding(new Insets(0, 10, 10, 10));

		details.setWrapText(true);
		details.setStyle("-fx-text-fill: " + FAILED + "; -fx-font-weight: bold;");
		buildMaskTools();
		rulesNote.setWrapText(true);
		for (var node : List.of(result, maskTools, drawTools, rulesNote, notes, details, unlimited))
			node.managedProperty().bind(node.visibleProperty());
		showDrawTools();
		result.setWrapText(true);
		reason.setWrapText(true);
		reason.setStyle("-fx-font-size: 1.05em;");
		notes.setWrapText(true);
		unlimited.setWrapText(true);
		unlimited.setStyle("-fx-text-fill: derive(-fx-text-base-color, 40%); -fx-font-size: 0.92em;");
		checks.setHgap(10);
		checks.setVgap(7);
		var side = new VBox(10, decision, result, reason, notes, details, new Separator(), heading("Checks"), checks,
				unlimited, new Separator(), heading("What preprocessing did"), did, maskTools);
		side.setPadding(new Insets(0, 14, 10, 4));
		var scroll = new ScrollPane(side);
		scroll.setFitToWidth(true);
		scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
		scroll.setFocusTraversable(false);
		scroll.setStyle("-fx-background-color: transparent;");

		var done = button("Looks right \u2014 next tile   \u23CE", "Enter. Keeps the marks as they are, changed or not",
				this::done);
		done.setMaxWidth(Double.MAX_VALUE);
		done.setStyle("-fx-font-size: 1.15em; -fx-font-weight: bold; -fx-base: " + OK + "; -fx-padding: 9;");
		var right = new BorderPane(scroll);
		right.setBottom(done);
		BorderPane.setMargin(done, new Insets(8, 14, 10, 4));
		right.setPrefWidth(SIDE);

		var root = new BorderPane(right);
		root.setTop(top);
		root.setLeft(left);
		var scene = new Scene(root, VIEW + SIDE + 30, VIEW + THUMB + 160);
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

	/** The captions on the picture, and the handle of the line between before and after. */
	private void buildOverlay() {
		for (var label : List.of(caption, rightCaption)) {
			label.setStyle(CAPTION_STYLE);
			label.setMouseTransparent(true);
			label.setLayoutY(10);
		}
		caption.setLayoutX(10);
		rightCaption.layoutXProperty().bind(rightCaption.widthProperty().negate().add(VIEW - 10));
		var circle = new Circle(13, Color.WHITE);
		circle.setStroke(Color.web("#333"));
		var arrows = new Label("\u25C2\u25B8");
		arrows.setStyle("-fx-font-size: 0.8em; -fx-text-fill: #333;");
		knob.getChildren().setAll(circle, arrows);
		knob.setMouseTransparent(true);
		knob.setLayoutY(VIEW / 2 - 13);
	}

	/** Buttons for the views of the whole tile. The layers have theirs below the picture. */
	private Node viewButtons() {
		var row = new HBox();
		for (var view : View.values()) {
			if (view.label == null)
				continue;
			var button = new ToggleButton(view.label);
			button.setFocusTraversable(false);
			button.setUserData(view);
			button.setToggleGroup(views);
			button.setTooltip(new Tooltip(switch (view) {
				case KEPT -> "Masked parts greyed with slate stripes, blood outlined in gold";
				case CURTAIN -> "Raw on the left, what the model gets on the right: drag across the picture";
				case CHANGE -> "How much the stain normalisation changed each colour";
				default -> view.caption;
			} + ". Left and right arrow go through every view."));
			row.getChildren().add(button);
		}
		views.selectedToggleProperty().addListener((v, o, n) -> {
			if (n != null && (shown.view() != n.getUserData()))
				show(new Shown((View)n.getUserData(), null));
		});
		views.getToggles().forEach(t -> t.setSelected(t.getUserData() == shown.view()));
		var box = new HBox(8, new Label("Show"), row);
		box.setAlignment(Pos.CENTER_LEFT);
		return box;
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
		// RadioButtons in effect: one is always chosen
		var marks = new ToggleGroup();
		for (var button : List.of(blackPen, colouredPen, fold, nonTissue, blood)) {
			button.setFocusTraversable(false);
			button.setToggleGroup(marks);
			button.setMaxWidth(Double.MAX_VALUE);
			button.setUserData(button == blackPen ? Corrections.BLACK_PEN : button == colouredPen ? Corrections.COLOURED_PEN
					: button == fold ? Corrections.FOLD : button == blood ? Corrections.BLOOD : Corrections.MASKED);
			HBox.setHgrow(button, Priority.ALWAYS);
		}
		blackPen.setTooltip(new Tooltip("Masked, so the model sees white"));
		colouredPen.setTooltip(new Tooltip("Blue, green or red pen: masked"));
		fold.setTooltip(new Tooltip("Folded tissue: masked"));
		nonTissue.setTooltip(new Tooltip("Debris, fibres and anything else that is not tissue: masked"));
		blood.setTooltip(new Tooltip("Kept, but left out of the stain normalisation"));
		marks.selectedToggleProperty().addListener((v, o, n) -> {
			if (n == null) {
				o.setSelected(true);
				return;
			}
			for (var toggle : marks.getToggles()) {
				var button = (ToggleButton)toggle;
				int mark = (int)button.getUserData();
				int color = mark == Corrections.BLOOD ? Layer.BLOOD.color : maskColor(mark);
				// Each button has its colour along the bottom, and is filled with it when chosen
				button.setStyle(button.isSelected()
						? String.format(Locale.ROOT, "-fx-base: #%06x; -fx-font-weight: bold;", color)
						: String.format(Locale.ROOT, "-fx-border-color: transparent transparent #%06x transparent; "
								+ "-fx-border-width: 0 0 3 0;", color));
			}
		});
		nonTissue.setSelected(true);
		choose(Tool.WAND);
		var size = new HBox(8, new Label("Size"), brush, wand);
		size.managedProperty().bind(size.visibleProperty());
		size.visibleProperty().bind(brush.visibleProperty().or(wand.visibleProperty()));
		size.setAlignment(Pos.CENTER_LEFT);
		help.setWrapText(true);
		drawTools.getChildren().setAll(new HBox(6, blackPen, colouredPen, fold), new HBox(6, nonTissue, blood), row, size, help,
				new HBox(6, button("Undo", "Ctrl+Z", this::undo),
						button("Reset", "Back to what the rules marked", this::resetMask)));
		var question = new Label("Is every masked (slate stripes) and blood (gold) part right? If not, fix them: "
				+ "the tile is then decided with your marks.");
		question.setWrapText(true);
		var version = new HBox(8, new Label("Marks shown"), ReviewPane.versionToggle(mine), new Label("X switches"));
		version.setAlignment(Pos.CENTER_LEFT);
		fix.setFocusTraversable(false);
		fix.setMaxWidth(Double.MAX_VALUE);
		fix.setTooltip(new Tooltip("Draw on the picture to mark pen, folds, other things that are not tissue, or blood"));
		fix.selectedProperty().addListener((v, o, n) -> {
			if (n)
				mine.set(true);
			showDrawTools();
		});
		maskTools.getChildren().setAll(new Separator(), heading("Marks"), question, version, fix, rulesNote, drawTools);
	}

	private void showDrawTools() {
		drawTools.setVisible(fix.isSelected() && mine.get());
		rulesNote.setVisible(fix.isSelected() && !mine.get());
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
				case N -> {
					nonTissue.setSelected(true);
					fix.setSelected(true);
				}
				case B -> {
					blackPen.setSelected(true);
					fix.setSelected(true);
				}
				case C -> {
					colouredPen.setSelected(true);
					fix.setSelected(true);
				}
				case F -> {
					fold.setSelected(true);
					fix.setSelected(true);
				}
				case R -> {
					blood.setSelected(true);
					fix.setSelected(true);
				}
				case W -> {
					choose(Tool.WAND);
					fix.setSelected(true);
				}
				case P -> {
					choose(Tool.PEN);
					fix.setSelected(true);
				}
				case E -> {
					choose(Tool.ERASE);
					fix.setSelected(true);
				}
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
		showDrawTools();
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
		show(review, server, tile, corrections, true);
	}

	/** The window's content, e.g. to take a picture of it. */
	javafx.scene.Parent root() {
		return stage.getScene().getRoot();
	}

	/** Whether every picture of the tile asked for last has been loaded. */
	boolean isLoaded() {
		return loaded != null;
	}

	/** @param onScreen open the window (off only to take a picture of its content) */
	void show(SlideReview review, ImageServer<BufferedImage> server, ReviewTile tile, Corrections corrections,
			boolean onScreen) {
		current = tile;
		loaded = null;
		drawing = false;
		wandImage = null;
		undo.clear();
		this.review = review;
		this.corrections = corrections;
		// The view chosen stays, so the user can go through tiles looking at one thing
		outlined = false;
		fix.setSelected(false);
		result.setVisible(false);
		large.setImage(null);
		bar.getChildren().clear();
		layers.getChildren().clear();
		zoom = 1;
		viewX = 0;
		viewY = 0;
		panning = false;
		zoomText.setText("1\u00D7");
		title.setText("Tile " + tile.col() + ", " + tile.row());
		describe();
		if (onScreen && !stage.isShowing())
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
					maskTools.setVisible(false);
					details.setText(message);
					details.setVisible(true);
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
		var status = current.status();
		decision.setText(status.equals(Corrections.KEPT) ? "\u2714  Kept" : "\u2716  Dropped: " + status);
		decision.setStyle(badge(status));
		var list = checks(review, current, mine.get() ? tissueNow() : null);
		reason.setText(why(current, list));
		var note = new ArrayList<String>();
		if (corrections != null && corrections.hasMask(current))
			note.add("\u2713 You checked this tile.");
		if (tried != null)
			note.add("With the thresholds you are trying on the slide: " + tried.status(current) + ".");
		notes.setText(String.join("\n", note));
		notes.setVisible(!note.isEmpty());
		details.setVisible(false);
		fillChecks(list);
		fillDid();
	}

	/** The share of tissue the marks shown leave, or null if it isn't known yet. */
	private Double tissueNow() {
		return loaded == null || loaded.mask == null ? null : tissueShare(loaded.found, marks());
	}

	private static String badge(String status) {
		var color = StatusColors.get(status);
		return String.format(Locale.ROOT, "-fx-font-weight: bold; -fx-font-size: 1.3em; "
				+ "-fx-padding: 5 14 5 14; -fx-background-radius: 6; -fx-text-fill: white; "
				+ "-fx-background-color: rgb(%d,%d,%d);", color.getRed(), color.getGreen(), color.getBlue());
	}

	/**
	 * What the rules measured that can drop a tile, in the order they are checked.
	 *
	 * @param tissue the share of tissue the marks shown leave, or null for the rules' measurement
	 */
	static List<Check> checks(SlideReview review, ReviewTile tile, Double tissue) {
		var filters = review.filters;
		var quality = filters.has("tile_quality") && filters.get("tile_quality").isJsonObject()
				? filters.getAsJsonObject("tile_quality") : new JsonObject();
		var values = tile.values();
		var list = new ArrayList<Check>();
		if (tissue != null || values.containsKey("tissue"))
			list.add(share("Tissue after masking", tissue != null ? tissue : values.get("tissue"),
					number(filters, "min_tissue_after_masking"), true, Corrections.TOO_LITTLE));
		if (values.containsKey("he_fraction"))
			list.add(share("H&E colour", values.get("he_fraction"), number(filters, "min_he_fraction"), true,
					"low H&E colour"));
		if (values.containsKey("texture"))
			list.add(least("Sharpness", values.get("texture"), number(quality, "min_texture"), "%.1f", null, "blurred"));
		if (values.containsKey("white_point"))
			list.add(least("Brightest areas", values.get("white_point"), number(quality, "min_white_point"), "%.0f",
					255.0, "dark wash"));
		if (values.containsKey("white"))
			list.add(share("White", values.get("white"), number(filters, "max_white"), false, "white after masking"));
		if (values.containsKey("black"))
			list.add(share("Black", values.get("black"), number(quality, "max_black"), false, "black ink"));
		if (values.containsKey("flat"))
			list.add(share("Flat colour", values.get("flat"), number(quality, "max_flat"), false, "flat colour"));
		if (values.containsKey("blue_ink"))
			list.add(share("Blue ink", values.get("blue_ink"), number(quality, "max_blue_ink"), false, "blue ink"));
		return list;
	}

	private static Double number(JsonObject settings, String name) {
		var value = settings.get(name);
		return value == null || value.isJsonNull() ? null : value.getAsDouble();
	}

	/** A check of a share of the tile, against a least (or else a most) share. */
	private static Check share(String name, double value, Double limit, boolean least, String status) {
		return new Check(name, percent(value), value, limit,
				limit == null ? null : (least ? "\u2265 " : "\u2264 ") + percent(limit),
				limit == null ? null : least ? value >= limit : value <= limit, status);
	}

	/**
	 * A check of a number against a least value.
	 *
	 * @param top the end of the gauge, or null for three times the limit
	 */
	private static Check least(String name, double value, Double min, String format, Double top, String status) {
		double end = top != null ? top : Math.max(value, min == null ? value : 3 * min);
		end = end > 0 ? end : 1;
		return new Check(name, String.format(Locale.ROOT, format, value), value / end, min == null ? null : min / end,
				min == null ? null : "\u2265 " + String.format(Locale.ROOT, format, min),
				min == null ? null : value >= min, status);
	}

	/** Why the tile was kept or dropped, in one sentence. */
	static String why(ReviewTile tile, List<Check> checks) {
		if (!tile.hasImage())
			return "Dropped before any image was made, so there is nothing to check.";
		if (tile.status().equals(Corrections.KEPT)) {
			long n = checks.stream().filter(c -> c.passed() != null).count();
			return n == 0 ? "No check has a limit set." : n == 1 ? "Passed the one check that has a limit."
					: "Passed all " + n + " checks that have a limit.";
		}
		var failed = checks.stream().filter(c -> Boolean.FALSE.equals(c.passed()) && tile.status().equals(c.status()))
				.findFirst().or(() -> checks.stream().filter(c -> Boolean.FALSE.equals(c.passed())).findFirst());
		return failed.map(c -> c.name() + " is " + c.value() + ": it needs " + c.limit() + ".")
				.orElse("Dropped by the rules: " + tile.status() + ".");
	}

	private void fillChecks(List<Check> list) {
		checks.getChildren().clear();
		var free = new ArrayList<String>();
		int row = 0;
		for (var check : list) {
			if (check.passed() == null) {
				free.add(check.name() + " " + check.value());
				continue;
			}
			boolean passed = check.passed();
			var icon = new Label(passed ? "\u2714" : "\u2716");
			icon.setStyle("-fx-font-weight: bold; -fx-text-fill: " + (passed ? OK : FAILED) + ";");
			var name = new Label(check.name());
			name.setStyle(passed ? "" : "-fx-font-weight: bold;");
			var value = new Label(check.value());
			value.setStyle("-fx-font-weight: bold;");
			var limit = new Label(check.limit());
			limit.setStyle("-fx-text-fill: derive(-fx-text-base-color, 40%);");
			checks.addRow(row++, icon, name, value, gauge(check), limit);
		}
		if (row == 0)
			checks.addRow(0, new Label(current.hasImage() ? "No check has a limit set." : "None: there is no image."));
		unlimited.setText("No limit set: " + String.join(" \u00B7 ", free));
		unlimited.setVisible(!free.isEmpty());
	}

	/** A bar for the value, with a mark at the limit. */
	private static Node gauge(Check check) {
		double w = 110;
		double h = 8;
		var back = new Rectangle(w, h, Color.web("#e2e2e2"));
		back.setArcWidth(4);
		back.setArcHeight(4);
		var fill = new Rectangle(Math.max(2, w * Math.clamp(check.fill(), 0, 1)), h,
				Color.web(Boolean.TRUE.equals(check.passed()) ? OK : FAILED));
		fill.setArcWidth(4);
		fill.setArcHeight(4);
		var pane = new Pane(back, fill);
		if (check.limitAt() != null) {
			var tick = new Rectangle(2, h + 8, Color.web("#333"));
			tick.setX(w * Math.clamp(check.limitAt(), 0, 1) - 1);
			tick.setY(-4);
			pane.getChildren().add(tick);
		}
		pane.setMinSize(w, h);
		pane.setMaxSize(w, h);
		return pane;
	}

	/** What preprocessing did to the tile, as tags. */
	private void fillDid() {
		did.getChildren().clear();
		if (!current.hasImage()) {
			did.getChildren().add(chip("Nothing: no image was made", "#555", "#ececec"));
			return;
		}
		double ink = current.value("ink");
		did.getChildren().add(ink > 0 ? chip("Ink masked " + percent(ink), "#2b323b", "#e3e6ea")
				: chip("No ink found", "#555", "#ececec"));
		if (current.value("normalised") == 1)
			did.getChildren().add(chip(String.format(Locale.ROOT, "Stain normalised: colours moved %.0f of 255",
					current.value("colour_change")), "#3f2f8f", "#e7e3fb"));
		else
			did.getChildren().add(chip("Not stain normalised", "#555", "#ececec"));
		if (current.value("rbc") > 0 && rawBlood(review) && current.value("normalised") == 1)
			did.getChildren().add(chip("Blood left as it was " + percent(current.value("rbc")), "#6b4f00", "#fdf0c4"));
	}

	private static Label chip(String text, String color, String background) {
		var label = new Label(text);
		label.setStyle("-fx-padding: 3 9 3 9; -fx-background-radius: 10; -fx-text-fill: " + color
				+ "; -fx-background-color: " + background + ";");
		return label;
	}

	/** Whether blood keeps its colour, rather than being normalised like the rest. */
	private static boolean rawBlood(SlideReview review) {
		var rbc = review.stain.get("rbc");
		return rbc != null && !rbc.isJsonNull() && rbc.getAsString().equals("raw");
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

	/** Say what the user's marks lead to, if they show them. */
	private void describeResult() {
		result.setVisible(loaded.mask != null && mine.get());
		if (!result.isVisible())
			return;
		var status = expected(current.status(), tissueShare(loaded.found, loaded.mask),
				number(review.filters, "min_tissue_after_masking"));
		if (status.equals(current.status())) {
			result.setText(Corrections.isAboutTissue(status) ? "Your marks give the same result."
					: "Your marks don't change this result.");
			result.setStyle("");
		} else {
			result.setText("With your marks: " + status);
			result.setStyle(badge(status));
		}
	}

	private void show(Shown shown) {
		this.shown = shown;
		outlined = false;
		views.getToggles().forEach(t -> t.setSelected(t.getUserData() == shown.view()));
		if (loaded != null)
			refresh();
	}

	/** Show only one layer, or everything again if it is shown already. */
	private void showLayer(Layer layer) {
		var chosen = new Shown(View.LAYER, layer);
		show(shown.equals(chosen) ? Shown.ALL.getFirst() : chosen);
	}

	/** Show the view before or after this one; the first follows the last. */
	private void showNext(int direction) {
		if (drawing || loaded == null || loaded.mask == null)
			return;
		var all = Shown.ALL;
		show(all.get(Math.floorMod(all.indexOf(shown) + direction, all.size())));
	}

	private void setShowRaw(boolean raw) {
		if (showRaw == raw || drawing)
			return;
		showRaw = raw;
		refreshLarge();
	}

	private void refreshLarge() {
		if (loaded == null)
			return;
		var view = showRaw || loaded.mask == null ? new Shown(View.RAW, null) : shown;
		large.setImage(SwingFXUtils.toFXImage(paint((int)VIEW, zoom, viewX, viewY, view, outlined && !showRaw), null));
		boolean curtain = view.view() == View.CURTAIN;
		knob.setVisible(curtain);
		knob.setLayoutX(split * VIEW - 13);
		rightCaption.setVisible(curtain);
		caption.setText(showRaw ? "Raw (let go of Space to go back)" : curtain ? "Raw" : caption(view));
	}

	private String caption(Shown shown) {
		if (shown.view() != View.LAYER)
			return shown.view().caption;
		return switch (shown.layer()) {
			case TISSUE -> "Tissue kept: what the model learns from";
			case BLOOD -> rawBlood(review) ? "Blood: kept, but its colour is not normalised"
					: "Blood: kept, and normalised like the rest";
			case MASKED -> "Masked: set to white, so the model sees no tissue here";
			case GLASS -> "Glass";
		};
	}

	/** A picture as the model makes it, at a size, scaled and moved like the large picture. */
	private BufferedImage draw(BufferedImage image, int size, double zoom, double x, double y) {
		var out = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
		var g = out.createGraphics();
		double scale = size * zoom / image.getWidth();
		// Far in, every pixel of the model's picture should be seen as it is. The slide itself is smoothed:
		// its pixels are finer than those of the marks, and cells are easier to recognise without blocks
		g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
				scale >= 3 && image != loaded.full && image != loaded.raw
						? java.awt.RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR
						: java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		g.translate(-x * size * zoom, -y * size * zoom);
		g.scale(scale, scale);
		g.drawImage(image, 0, 0, null);
		g.dispose();
		return out;
	}

	/** How much the stain normalisation changed the colours. */
	private BufferedImage change() {
		// At the size of the final tile, or the lost detail would hide the change of colour
		return difference(scale(scale(whiteOut(loaded.raw, marks()), loaded.finalTile.getWidth()), SIZE),
				scale(finalTile(), SIZE));
	}

	/**
	 * The part of a view that is in sight, drawn at the size it is shown, so outlines stay thin.
	 *
	 * @param outline outline the marks on a view that doesn't show them itself
	 */
	private BufferedImage paint(int size, double zoom, double x, double y, Shown shown, boolean outline) {
		var view = shown.view();
		var slide = size < 300 ? loaded.raw : loaded.full;
		var out = draw(switch (view) {
			case KEPT, LAYER, RAW, CURTAIN -> slide;
			case FINAL -> finalTile();
			case CHANGE -> change();
		}, size, zoom, x, y);
		int[] px = out.getRGB(0, 0, size, size, null, 0, size);
		if (view == View.CURTAIN) {
			int[] after = draw(finalTile(), size, zoom, x, y).getRGB(0, 0, size, size, null, 0, size);
			int cut = (int)Math.round(split * size);
			for (int i = 0; i < px.length; i++) {
				int at = i % size;
				px[i] = Math.abs(at - cut) <= 1 ? 0xFFFFFF : at > cut ? after[i] : px[i];
			}
		}
		boolean marks = loaded.mask != null && (view == View.KEPT || view == View.LAYER || outline);
		if (marks) {
			int w = loaded.mask.getWidth();
			int h = loaded.mask.getHeight();
			int[] mask = marks().getRaster().getSamples(0, 0, w, h, 0, (int[])null);
			int[] found = loaded.found.getRaster().getSamples(0, 0, w, h, 0, (int[])null);
			var cols = new int[size];
			var rows = new int[size];
			for (int i = 0; i < size; i++) {
				cols[i] = Math.clamp((int)((x + (i + 0.5) / (size * zoom)) * w), 0, w - 1);
				rows[i] = Math.clamp((int)((y + (i + 0.5) / (size * zoom)) * h), 0, h - 1);
			}
			var layer = new int[size * size];
			var colors = new int[size * size];
			for (int i = 0; i < layer.length; i++) {
				int at = rows[i / size] * w + cols[i % size];
				layer[i] = Layer.of(mask[at], found[at]).ordinal();
				colors[i] = maskColor(mask[at]);
			}
			draw(px, layer, colors, size, shown, outline);
			if (size * zoom / w >= GRID_PX) {
				for (int i = 0; i < px.length; i++) {
					int at = i % size;
					int row = i / size;
					if (at > 0 && cols[at] != cols[at - 1] || row > 0 && rows[row] != rows[row - 1])
						px[i] = mix(px[i], 0x808080, 0.3);
				}
			}
		}
		out.setRGB(0, 0, size, size, px, 0, size);
		return out;
	}

	/**
	 * Draw the layers on a picture.
	 *
	 * @param layer the {@link Layer} of every pixel, by its ordinal
	 * @param maskColors the {@link #maskColor(int)} of every pixel
	 */
	static void draw(int[] px, int[] layer, int[] maskColors, int size, Shown shown, boolean outline) {
		int masked = Layer.MASKED.ordinal();
		int blood = Layer.BLOOD.ordinal();
		int tissue = Layer.TISSUE.ordinal();
		// Lines 2 pixels wide on the large picture, 1 on the small ones
		int d = size >= 300 ? 2 : 1;
		// Blood is often many specks: outlined one by one they hide the tissue, so small ones are left out
		var bloodArea = shown.view() == View.KEPT ? smooth(layer, size, blood, 2 * d) : null;
		for (int i = 0; i < px.length; i++) {
			int x = i % size;
			int y = i / size;
			int c = layer[i];
			int rgb = px[i];
			switch (shown.view()) {
				case KEPT -> {
					if (c == masked) {
						rgb = mix(grey(rgb), 0xFFFFFF, 0.55);
						if ((x + y) / (3 * d) % 3 == 0)
							rgb = mix(rgb, maskColors[i], 0.55);
						if (isEdge(layer, size, x, y, d))
							rgb = edgeColor(maskColors[i]);
					} else {
						if (bloodArea[i])
							rgb = isEdge(bloodArea, size, x, y, d) ? Layer.BLOOD.color : mix(rgb, Layer.BLOOD.color, 0.15);
					}
				}
				case LAYER -> {
					int chosen = shown.layer().ordinal();
					if (chosen == tissue)
						rgb = c == tissue ? rgb : mix(grey(rgb), 0xFFFFFF, 0.6);
					else if (c == chosen) {
						int color = c == masked ? maskColors[i] : shown.layer().color;
						rgb = isEdge(layer, size, x, y, d) ? darker(color) : mix(grey(rgb), color, 0.5);
					}
					else
						rgb = mix(grey(rgb), 0xFFFFFF, 0.45);
				}
				default -> {
					if (outline && (c == masked || c == blood) && isEdge(layer, size, x, y, d))
						rgb = c == masked ? edgeColor(maskColors[i]) : Layer.BLOOD.color;
				}
			}
			px[i] = rgb;
		}
	}

	private static int edgeColor(int maskColor) {
		return maskColor == Layer.MASKED.color ? MASK_EDGE : maskColor;
	}

	/** Whether a pixel is within d pixels of one of another layer, on the same row or column. */
	private static boolean isEdge(int[] layer, int size, int x, int y, int d) {
		int c = layer[y * size + x];
		return layer[y * size + Math.max(0, x - d)] != c || layer[y * size + Math.min(size - 1, x + d)] != c
				|| layer[Math.max(0, y - d) * size + x] != c || layer[Math.min(size - 1, y + d) * size + x] != c;
	}

	/** Whether a pixel inside an area is within d pixels of its edge. */
	private static boolean isEdge(boolean[] area, int size, int x, int y, int d) {
		return area[y * size + x] && (!area[y * size + Math.max(0, x - d)] || !area[y * size + Math.min(size - 1, x + d)]
				|| !area[Math.max(0, y - d) * size + x] || !area[Math.min(size - 1, y + d) * size + x]);
	}

	/** The pixels of a layer, smoothed: a pixel is in it if most of those within r of it are. */
	static boolean[] smooth(int[] layer, int size, int c, int r) {
		var sum = new int[(size + 1) * (size + 1)];
		int n = size + 1;
		for (int y = 0; y < size; y++) {
			for (int x = 0; x < size; x++)
				sum[(y + 1) * n + x + 1] = (layer[y * size + x] == c ? 1 : 0) + sum[y * n + x + 1] + sum[(y + 1) * n + x]
						- sum[y * n + x];
		}
		var in = new boolean[size * size];
		for (int y = 0; y < size; y++) {
			for (int x = 0; x < size; x++) {
				int x0 = Math.max(0, x - r);
				int y0 = Math.max(0, y - r);
				int x1 = Math.min(size, x + r + 1);
				int y1 = Math.min(size, y + r + 1);
				int count = sum[y1 * n + x1] - sum[y0 * n + x1] - sum[y1 * n + x0] + sum[y0 * n + x0];
				in[y * size + x] = 2 * count > (x1 - x0) * (y1 - y0);
			}
		}
		return in;
	}

	private static int mix(int rgb, int color, double amount) {
		int out = 0;
		for (int shift = 16; shift >= 0; shift -= 8)
			out = out << 8 | (int)Math.round((rgb >> shift & 0xFF) * (1 - amount) + (color >> shift & 0xFF) * amount);
		return out;
	}

	private static int grey(int rgb) {
		int v = (int)(0.3 * (rgb >> 16 & 0xFF) + 0.59 * (rgb >> 8 & 0xFF) + 0.11 * (rgb & 0xFF));
		return v << 16 | v << 8 | v;
	}

	private static int darker(int rgb) {
		return mix(rgb, 0, 0.3);
	}

	/** Share of the tile in each {@link Layer}, by its ordinal. */
	static double[] shares(BufferedImage found, BufferedImage marks) {
		var shares = new double[Layer.values().length];
		int w = found.getWidth();
		int h = found.getHeight();
		for (int y = 0; y < h; y++) {
			for (int x = 0; x < w; x++)
				shares[Layer.of(marks.getRaster().getSample(x, y, 0), found.getRaster().getSample(x, y, 0)).ordinal()]++;
		}
		for (int i = 0; i < shares.length; i++)
			shares[i] /= w * h;
		return shares;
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
		describe();
		refreshLarge();
		refreshLayers();
	}

	/** The bar of how the tile is made up, and a picture of each layer below it. */
	private void refreshLayers() {
		bar.getChildren().clear();
		layers.getChildren().clear();
		if (loaded.mask == null)
			return;
		var shares = shares(loaded.found, marks());
		var parts = new ArrayList<Layer>();
		for (var layer : Layer.values()) {
			if (layer != Layer.GLASS && shares[layer.ordinal()] >= 0.0005)
				parts.add(layer);
		}
		// What is left of the bar is glass
		boolean rest = shares[Layer.GLASS.ordinal()] >= 0.0005;
		Tooltip.install(bar, new Tooltip("The empty part is background: " + percent(shares[Layer.GLASS.ordinal()])));
		// Gaps of 2 pixels between the parts
		double room = VIEW - 2 * (parts.size() - 1);
		for (var layer : parts) {
			var part = new Region();
			double width = Math.max(2, room * shares[layer.ordinal()]);
			part.setMinWidth(width);
			part.setPrefWidth(width);
			part.setMaxWidth(width);
			part.setMinHeight(14);
			boolean first = layer == parts.getFirst();
			boolean end = layer == parts.getLast() && !rest;
			String radius = first && end ? "4" : first ? "4 0 0 4" : end ? "0 4 4 0" : "0";
			part.setStyle(layer.css() + " -fx-background-radius: " + radius + ";");
			Tooltip.install(part, new Tooltip(layer.label + ": " + percent(shares[layer.ordinal()])));
			part.setOnMouseClicked(e -> showLayer(layer));
			bar.getChildren().add(part);
		}
		for (var layer : Layer.values()) {
			if (layer == Layer.GLASS)
				continue;
			var chosen = shown.equals(new Shown(View.LAYER, layer));
			var picture = new ImageView(SwingFXUtils.toFXImage(paint(THUMB, 1, 0, 0, new Shown(View.LAYER, layer), false),
					null));
			var frame = new VBox(picture);
			frame.setStyle(String.format(Locale.ROOT, "-fx-padding: 3; -fx-background-color: %s;",
					chosen ? String.format(Locale.ROOT, "#%06x", layer.color) : "transparent"));
			var swatch = new Region();
			swatch.setMinSize(12, 12);
			swatch.setMaxSize(12, 12);
			swatch.setStyle(layer.css() + " -fx-background-radius: 2;");
			var name = new Label(layer.label + "  " + percent(shares[layer.ordinal()]));
			name.setStyle(chosen ? "-fx-font-weight: bold;" : "");
			var label = new HBox(5, swatch, name);
			label.setAlignment(Pos.CENTER_LEFT);
			var box = new VBox(3, frame, label);
			box.setCursor(Cursor.HAND);
			box.setOnMouseClicked(e -> showLayer(layer));
			Tooltip.install(box, new Tooltip(chosen ? "Click to show everything again" : "Show only this"));
			layers.getChildren().add(box);
		}
	}

	/** What the rules mark: ink is masked (and glass if the config says so), and blood is left as it is. */
	static BufferedImage markedByRules(SlideReview review, BufferedImage found) {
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
						&& (marks == null || !Corrections.isMasked(marks.getRaster().getSample(x, y, 0))))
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
			panning = !drawing && (!canDraw() || tool == Tool.MOVE || e.getButton() == MouseButton.MIDDLE
					|| e.isShortcutDown());
			if (!drawing && isCurtain() && e.getButton() == MouseButton.PRIMARY && !e.isShortcutDown()) {
				panning = false;
				moveSplit(e);
				return;
			}
			moveCursor(e);
			if (panning || drawing || !canDraw())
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
			if (!drawing && !panning && isCurtain()) {
				moveSplit(e);
			} else if (drawing) {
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
		for (var button : List.of(blackPen, colouredPen, fold, blood)) {
			if (button.isSelected())
				return (int)button.getUserData();
		}
		return Corrections.MASKED;
	}

	/** Whether the picture is the one with the line between before and after. */
	private boolean isCurtain() {
		return shown.view() == View.CURTAIN && !showRaw && loaded != null && loaded.mask != null;
	}

	private void moveSplit(MouseEvent e) {
		split = Math.clamp(e.getX() / VIEW, 0, 1);
		refreshLarge();
	}

	/** Whether a click on the picture draws: only once the user asked to fix the marks. */
	private boolean canDraw() {
		return fix.isSelected() && maskTools.isVisible() && corrections != null && loaded != null
				&& loaded.mask != null && !showRaw && !isCurtain();
	}

	private void moveCursor(MouseEvent e) {
		if (isCurtain() && !panning) {
			cursor.setVisible(false);
			canvas.setCursor(Cursor.H_RESIZE);
			return;
		}
		if (panning || !canDraw() || selectedTool() == Tool.MOVE) {
			cursor.setVisible(false);
			canvas.setCursor(panning ? Cursor.CLOSED_HAND : zoom > 1 ? Cursor.OPEN_HAND : Cursor.DEFAULT);
			return;
		}
		cursor.setVisible(true);
		canvas.setCursor(selectedTool() == Tool.WAND ? Cursor.CROSSHAIR : Cursor.NONE);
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
			details.setVisible(true);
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

	static BufferedImage readRaw(SlideReview review, ImageServer<BufferedImage> server, ReviewTile tile, int size)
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
				out.setRGB(x, y, was == is ? finalTile.getRGB(x, y) : Corrections.isMasked(is) ? 0xFFFFFF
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

	static BufferedImage whiteOut(BufferedImage raw, BufferedImage mask) {
		var out = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < SIZE; y++) {
			for (int x = 0; x < SIZE; x++)
				out.setRGB(x, y, Corrections.isMasked(maskAt(mask, x, y)) ? 0xFFFFFF : raw.getRGB(x, y));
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

	/** A share as a percentage with at most one decimal: 45.2%, 25%. */
	static String percent(double share) {
		var text = String.format(Locale.ROOT, "%.1f", 100 * share);
		return (text.endsWith(".0") ? text.substring(0, text.length() - 2) : text) + "%";
	}

}
