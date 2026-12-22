package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.IntConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;

import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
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
	private static final int INK_COLOR = 0xFFE000;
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

	/**
	 * @param step called with -1 or 1 to move to the previous or next tile
	 * @param closed called when the user closes the window
	 */
	TileWindow(Window owner, IntConsumer step, Runnable closed) {
		var previous = new Button("Previous");
		previous.setOnAction(e -> step.accept(-1));
		var next = new Button("Next");
		next.setOnAction(e -> step.accept(1));
		title.setStyle("-fx-font-weight: bold; -fx-font-size: 1.2em;");
		details.setWrapText(true);
		images.setPrefWrapLength(5 * (VIEW + 10));
		var content = new VBox(10, images, details);
		content.setPadding(new Insets(10));
		var scroll = new ScrollPane(content);
		scroll.setFitToWidth(true);
		var top = new HBox(10, previous, next, title);
		top.setPadding(new Insets(10, 10, 0, 10));
		var root = new BorderPane(scroll);
		root.setTop(top);
		var scene = new Scene(root, 5 * (VIEW + 10) + 40, 620);
		scene.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
			if (e.getCode() == KeyCode.LEFT)
				step.accept(-1);
			else if (e.getCode() == KeyCode.RIGHT)
				step.accept(1);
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

	void show(SlideReview review, ImageServer<BufferedImage> server, ReviewTile tile) {
		current = tile;
		title.setText("Column " + tile.col() + ", row " + tile.row() + ": " + tile.status());
		details.setText(describe(review, tile));
		if (!stage.isShowing())
			stage.show();
		pool.execute(() -> {
			if (current != tile)
				return;
			var panels = new ArrayList<Panel>();
			String error = null;
			try {
				load(review, server, tile, panels);
			} catch (IOException | RuntimeException e) {
				logger.warn("Could not load tile {}", tile.key(), e);
				error = "Could not load every image: " + e.getMessage();
			}
			var message = error;
			Platform.runLater(() -> {
				if (current != tile)
					return;
				images.getChildren().setAll(panels.stream().map(TileWindow::view).toList());
				if (message != null)
					details.setText(message + "\n\n" + details.getText());
			});
		});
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

	private static void load(SlideReview review, ImageServer<BufferedImage> server, ReviewTile tile,
			List<Panel> panels) throws IOException {
		var raw = readRaw(review, server, tile);
		panels.add(new Panel("Raw", raw));
		if (!tile.hasImage())
			return;
		var mask = review.readMask(tile);
		panels.add(new Panel("Ink yellow, blood green, glass blue", highlight(raw, mask)));
		boolean maskGlass = isTrue(review.filters, "mask_background");
		var masked = whiteOut(raw, mask, SlideReview.INK | (maskGlass ? SlideReview.GLASS : 0));
		panels.add(new Panel(maskGlass ? "Ink and glass masked" : "Ink masked", masked));
		var small = review.readFinal(tile);
		var result = scale(small, SIZE);
		panels.add(new Panel(tile.status().equals("kept") ? "Final: what the model gets"
				: "Final if it had been kept (it was dropped)", result));
		panels.add(new Panel("Change from masked to final (brighter = more)", 
				// At the size of the final tile, or the lost detail would hide the change of colour
				difference(scale(scale(masked, small.getWidth()), SIZE), result)));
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

	static BufferedImage highlight(BufferedImage raw, BufferedImage mask) {
		var out = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < SIZE; y++) {
			for (int x = 0; x < SIZE; x++) {
				int bits = maskAt(mask, x, y);
				int rgb = raw.getRGB(x, y);
				if ((bits & SlideReview.INK) != 0)
					rgb = blend(rgb, INK_COLOR);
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

	static BufferedImage whiteOut(BufferedImage raw, BufferedImage mask, int bits) {
		var out = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < SIZE; y++) {
			for (int x = 0; x < SIZE; x++)
				out.setRGB(x, y, (maskAt(mask, x, y) & bits) != 0 ? 0xFFFFFF : raw.getRGB(x, y));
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
