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
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Slider;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.stage.Window;
import qupath.lib.common.ThreadTools;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.regions.RegionRequest;

/**
 * Shows one tile at every step of preprocessing. It stays open: clicking another tile updates it.
 */
class TileWindow {

	private static final Logger logger = LoggerFactory.getLogger(TileWindow.class);

	private static final int SIZE = 448;
	private static final double VIEW = 300;
	private static final int MASK_COLOR = 0xFFE000;
	private static final int RBC_COLOR = 0x00E050;
	private static final int GLASS_COLOR = 0x30A0FF;

	private final Stage stage = new Stage();
	private final FlowPane images = new FlowPane(10, 10);
	private final Label title = new Label();
	private final Label details = new Label();
	private final ExecutorService pool = Executors.newSingleThreadExecutor(
			ThreadTools.createThreadFactory("tile-review-window-", true));
	/** The latest tile asked for. Results for an earlier one are thrown away. */
	private volatile ReviewTile current;

	private record Panel(String name, BufferedImage image) {}

	/** What the images of a tile are made from. The mask fields are null if the tile has no image. */
	private static class Loaded {
		BufferedImage raw;
		/** What preprocessing found: ink, blood and glass. */
		BufferedImage found;
		/** What should be masked: the user's correction if there is one, otherwise what the rules masked. */
		BufferedImage mask;
		BufferedImage finalTile;
	}

	/** The keys 1 to 9 drop the tile for these reasons. */
	private static final List<String> REASONS = List.of("not tissue", "blurred", "ink", "fold", "blood",
			"stain or wash", "debris");

	private SlideReview review;
	private Corrections corrections;
	private Loaded loaded;
	/** True while the rules' decision is hidden. */
	private boolean blind;
	private final Consumer<Corrections.Answer> answered;
	private final Label answer = new Label();
	private final FlowPane verdicts = new FlowPane(6, 6);
	private final CheckBox paint = new CheckBox("Paint the mask (P)");
	private final Slider brush = new Slider(1, 40, 8);
	private final HBox maskTools = new HBox(8);
	private final ArrayDeque<BufferedImage> undo = new ArrayDeque<>();
	private double lastX;
	private double lastY;

	/**
	 * @param step called with -1 or 1 to move to the previous or next tile
	 * @param answered called with the answer for the tile shown, or null to remove it
	 * @param closed called when the user closes the window
	 */
	TileWindow(Window owner, IntConsumer step, Consumer<Corrections.Answer> answered, Runnable closed) {
		this.answered = answered;
		var previous = new Button("Previous");
		previous.setOnAction(e -> step.accept(-1));
		var next = new Button("Next");
		next.setOnAction(e -> step.accept(1));
		title.setStyle("-fx-font-weight: bold; -fx-font-size: 1.2em;");
		details.setWrapText(true);
		images.setPrefWrapLength(5 * (VIEW + 10));
		answer.setStyle("-fx-font-weight: bold;");
		addVerdict("Keep (K)", new Corrections.Answer(Corrections.Verdict.KEEP, null));
		addVerdict("Drop (D)", new Corrections.Answer(Corrections.Verdict.DROP, null));
		for (int i = 0; i < REASONS.size(); i++)
			addVerdict((i + 1) + " " + REASONS.get(i), new Corrections.Answer(Corrections.Verdict.DROP, REASONS.get(i)));
		addVerdict("Unsure (U)", new Corrections.Answer(Corrections.Verdict.UNSURE, null));
		addVerdict("Clear", null);
		brush.setPrefWidth(110);
		var confirm = new Button("Mask is right (M)");
		confirm.setOnAction(e -> saveMask());
		var undoButton = new Button("Undo (Ctrl+Z)");
		undoButton.setOnAction(e -> undo());
		var reset = new Button("Reset mask");
		reset.setOnAction(e -> resetMask());
		maskTools.setAlignment(Pos.CENTER_LEFT);
		maskTools.getChildren().setAll(paint, new Label("Brush"), brush, undoButton, reset, confirm,
				new Label("Left button masks, right button unmasks."));
		for (var node : List.of(verdicts, maskTools, answer))
			node.managedProperty().bind(node.visibleProperty());
		var content = new VBox(10, new HBox(10, new Label("This tile should be:"), answer), verdicts, images,
				maskTools, details);
		content.setPadding(new Insets(10));
		var scroll = new ScrollPane(content);
		scroll.setFitToWidth(true);
		var top = new HBox(10, previous, next, title);
		top.setPadding(new Insets(10, 10, 0, 10));
		var root = new BorderPane(scroll);
		root.setTop(top);
		var scene = new Scene(root, 5 * (VIEW + 10) + 40, 740);
		scene.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
			if (e.getCode() == KeyCode.LEFT)
				step.accept(-1);
			else if (e.getCode() == KeyCode.RIGHT)
				step.accept(1);
			else if (e.isShortcutDown() && e.getCode() == KeyCode.Z)
				undo();
			else if (!e.isShortcutDown() && answerKey(e.getCode()))
				logger.trace("Answered with {}", e.getCode());
			else if (e.getCode() == KeyCode.ESCAPE) {
				stage.close();
				closed.run();
			} else
				return;
			e.consume();
		});
		stage.initOwner(owner);
		stage.setTitle("Tile");
		stage.setScene(scene);
		stage.setOnCloseRequest(e -> closed.run());
	}

	Stage getStage() {
		return stage;
	}

	void hide() {
		current = null;
		stage.hide();
	}

	private void addVerdict(String text, Corrections.Answer value) {
		var button = new Button(text);
		button.setFocusTraversable(false);
		button.setOnAction(e -> answered.accept(value));
		verdicts.getChildren().add(button);
	}

	private boolean answerKey(KeyCode code) {
		if (corrections == null)
			return false;
		switch (code) {
			case K -> answered.accept(new Corrections.Answer(Corrections.Verdict.KEEP, null));
			case D -> answered.accept(new Corrections.Answer(Corrections.Verdict.DROP, null));
			case U -> answered.accept(new Corrections.Answer(Corrections.Verdict.UNSURE, null));
			case P -> {
				if (maskTools.isVisible())
					paint.setSelected(!paint.isSelected());
			}
			case M -> {
				if (maskTools.isVisible())
					saveMask();
			}
			default -> {
				int digit = code.isDigitKey() && !code.getChar().isEmpty() ? code.getChar().charAt(0) - '1' : -1;
				if (digit < 0 || digit >= REASONS.size())
					return false;
				answered.accept(new Corrections.Answer(Corrections.Verdict.DROP, REASONS.get(digit)));
			}
		}
		return true;
	}

	/**
	 * @param corrections where to keep the user's corrections, or null if they can't be kept
	 * @param blind show only the raw tile, not what the rules decided
	 */
	void show(SlideReview review, ImageServer<BufferedImage> server, ReviewTile tile, Corrections corrections,
			boolean blind) {
		current = tile;
		loaded = null;
		undo.clear();
		this.review = review;
		this.corrections = corrections;
		this.blind = blind;
		title.setText(blind ? "Random check" : "Column " + tile.col() + ", row " + tile.row() + ": " + tile.status());
		verdicts.setDisable(corrections == null);
		maskTools.setVisible(false);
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
						result.mask = maskedByRules(review, result.found);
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
					// Without every image, a mask painted here could be wrong
					images.getChildren().clear();
					details.setText(message + "\n\n" + details.getText());
					return;
				}
				loaded = result;
				maskTools.setVisible(corrections != null && result.mask != null);
				refresh();
			});
		});
	}

	/** Update the texts, e.g. after a new answer. */
	void describe() {
		if (current == null)
			return;
		var given = corrections == null ? null : corrections.get(current);
		answer.setText(corrections == null ? "(corrections are off, see the Tile review tab)"
				: given == null ? "not answered" : given.verdict().id() + (given.reason() == null ? "" : ", " + given.reason()));
		var text = blind ? "What the rules decided is hidden until you have answered." : describe(review, current);
		if (!blind && corrections != null && corrections.hasMask(current))
			text = "You corrected or confirmed the mask of this tile.\n" + text;
		details.setText(text);
	}

	/** Draw the images again from what is loaded. */
	private void refresh() {
		var panels = panels(review, current, loaded);
		var views = panels.stream().map(TileWindow::view).toList();
		if (loaded.mask != null)
			installBrush((ImageView)views.get(1).getChildren().getLast());
		images.getChildren().setAll(views);
	}

	private static List<Panel> panels(SlideReview review, ReviewTile tile, Loaded loaded) {
		var panels = new ArrayList<Panel>();
		panels.add(new Panel("Raw", loaded.raw));
		if (loaded.mask == null)
			return panels;
		panels.add(new Panel("Masked yellow, blood green, glass blue", highlight(loaded.raw, loaded.found, loaded.mask)));
		var masked = whiteOut(loaded.raw, loaded.mask);
		panels.add(new Panel("After masking", masked));
		var result = scale(loaded.finalTile, SIZE);
		panels.add(new Panel(tile.status().equals("kept") ? "Final: what the model gets now"
				: "Final if it had been kept (it was dropped)", result));
		// At the size of the final tile, or the lost detail would hide the change of colour
		panels.add(new Panel("Change from masked to final (brighter = more)",
				difference(scale(scale(masked, loaded.finalTile.getWidth()), SIZE), result)));
		return panels;
	}

	/** 1 where the rules mask: ink, and glass if the config says so. */
	private static BufferedImage maskedByRules(SlideReview review, BufferedImage found) {
		int bits = SlideReview.INK | (isTrue(review.filters, "mask_background") ? SlideReview.GLASS : 0);
		var out = new BufferedImage(found.getWidth(), found.getHeight(), BufferedImage.TYPE_BYTE_GRAY);
		for (int y = 0; y < out.getHeight(); y++) {
			for (int x = 0; x < out.getWidth(); x++)
				out.getRaster().setSample(x, y, 0, (found.getRaster().getSample(x, y, 0) & bits) != 0 ? 1 : 0);
		}
		return out;
	}

	private void installBrush(ImageView view) {
		view.addEventHandler(MouseEvent.MOUSE_PRESSED, e -> {
			if (!paint.isSelected())
				return;
			undo.push(copy(loaded.mask));
			if (undo.size() > 30)
				undo.removeLast();
			lastX = e.getX();
			lastY = e.getY();
			stroke(view, e);
		});
		view.addEventHandler(MouseEvent.MOUSE_DRAGGED, e -> {
			if (paint.isSelected())
				stroke(view, e);
		});
		view.addEventHandler(MouseEvent.MOUSE_RELEASED, e -> {
			if (!paint.isSelected())
				return;
			saveMask();
			refresh();
		});
	}

	/** Paint from the last position to this one. */
	private void stroke(ImageView view, MouseEvent e) {
		int value = e.getButton() == MouseButton.SECONDARY || e.isSecondaryButtonDown() ? 0 : 1;
		double scale = loaded.mask.getWidth() / VIEW;
		paintLine(loaded.mask, lastX * scale, lastY * scale, e.getX() * scale, e.getY() * scale,
				brush.getValue() * scale, value);
		lastX = e.getX();
		lastY = e.getY();
		view.setImage(SwingFXUtils.toFXImage(highlight(loaded.raw, loaded.found, loaded.mask), null));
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

	private void undo() {
		if (loaded == null || undo.isEmpty())
			return;
		loaded.mask = undo.pop();
		saveMask();
		refresh();
	}

	private void resetMask() {
		if (loaded == null || loaded.mask == null)
			return;
		undo.push(copy(loaded.mask));
		loaded.mask = maskedByRules(review, loaded.found);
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

	private static VBox view(Panel panel) {
		var view = new ImageView(SwingFXUtils.toFXImage(panel.image(), null));
		view.setFitWidth(VIEW);
		view.setFitHeight(VIEW);
		var label = new Label(panel.name());
		label.setWrapText(true);
		label.setMaxWidth(VIEW);
		return new VBox(4, label, view);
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

	static BufferedImage highlight(BufferedImage raw, BufferedImage found, BufferedImage mask) {
		var out = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < SIZE; y++) {
			for (int x = 0; x < SIZE; x++) {
				int bits = maskAt(found, x, y);
				int rgb = raw.getRGB(x, y);
				if (maskAt(mask, x, y) != 0)
					rgb = blend(rgb, MASK_COLOR);
				else if ((bits & SlideReview.RBC) != 0)
					rgb = blend(rgb, RBC_COLOR);
				else if ((bits & SlideReview.GLASS) != 0)
					rgb = blend(rgb, GLASS_COLOR);
				out.setRGB(x, y, rgb);
			}
		}
		return out;
	}

	private static int blend(int a, int b) {
		return ((a & 0xFEFEFE) >> 1) + ((b & 0xFEFEFE) >> 1);
	}

	static BufferedImage whiteOut(BufferedImage raw, BufferedImage mask) {
		var out = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < SIZE; y++) {
			for (int x = 0; x < SIZE; x++)
				out.setRGB(x, y, maskAt(mask, x, y) != 0 ? 0xFFFFFF : raw.getRGB(x, y));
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
