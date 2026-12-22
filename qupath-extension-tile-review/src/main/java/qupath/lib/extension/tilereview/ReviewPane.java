package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javafx.beans.property.StringProperty;
import javafx.event.EventHandler;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.Slider;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
import qupath.fx.dialogs.FileChoosers;
import qupath.lib.common.GeneralTools;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.prefs.PathPrefs;
import qupath.lib.gui.tools.ColorToolsFX;
import qupath.lib.gui.viewer.QuPathViewer;
import qupath.lib.gui.viewer.tools.PathTools;
import qupath.lib.images.ImageData;

/**
 * The side tab: finds the review of the open slide, and holds the counts, filters and ways to compare.
 */
class ReviewPane {

	private static final Logger logger = LoggerFactory.getLogger(ReviewPane.class);

	private static final double CURTAIN_GRAB_PX = 8;

	private final StringProperty folder = PathPrefs.createPersistentPreference("tileReviewFolder", "");

	private final QuPathGUI qupath;
	private final VBox content = new VBox(8);
	private final ScrollPane root = new ScrollPane(content);
	private final Label message = new Label();
	private final VBox controls = new VBox(8);
	private final VBox statusRows = new VBox(4);
	private final Label shown = new Label();
	private final CheckBox processed = new CheckBox("Processed tiles");
	private final CheckBox outlines = new CheckBox("Outlines");
	private final CheckBox curtain = new CheckBox("Curtain (drag the line)");
	private final Slider opacity = new Slider(0, 1, 1);
	private final Map<TileFilter.Change, CheckBox> changeBoxes = new EnumMap<>(TileFilter.Change.class);

	private final TileFilter filter = new TileFilter();
	private final TileWindow window;
	private double curtainAt = 0.5;
	private boolean draggingCurtain;
	private boolean installing;

	private QuPathViewer viewer;
	private ReviewOverlay overlay;

	private final EventHandler<MouseEvent> mouse = this::handleMouse;
	private final EventHandler<KeyEvent> keys = this::handleKey;

	ReviewPane(QuPathGUI qupath) {
		this.qupath = qupath;
		window = new TileWindow(qupath.getStage(), this::step, () -> select(null));

		var choose = new Button("Review folder...");
		choose.setOnAction(e -> chooseFolder());
		var reload = new Button("Reload");
		reload.setOnAction(e -> load());
		message.setWrapText(true);

		processed.setSelected(true);
		outlines.setSelected(true);
		for (var box : List.of(processed, outlines, curtain))
			box.selectedProperty().addListener((v, o, n) -> applyView());
		opacity.valueProperty().addListener((v, o, n) -> applyView());
		var hold = new Button("Hold to see raw (or hold `)");
		hold.setOnMousePressed(e -> showRaw(true));
		hold.setOnMouseReleased(e -> showRaw(false));
		var fade = new HBox(8, new Label("Fade"), opacity);
		HBox.setHgrow(opacity, Priority.ALWAYS);

		var changes = new VBox(4);
		for (var change : TileFilter.Change.values()) {
			var box = new CheckBox();
			box.setWrapText(true);
			box.selectedProperty().addListener((v, o, n) -> {
				if (n)
					filter.changes.add(change);
				else
					filter.changes.remove(change);
				filterChanged();
			});
			changeBoxes.put(change, box);
			changes.getChildren().add(box);
		}

		var previous = new Button("Previous");
		previous.setOnAction(e -> step(-1));
		var next = new Button("Next");
		next.setOnAction(e -> step(1));

		controls.getChildren().setAll(
				heading("Compare"), processed, outlines, curtain, fade, hold,
				new Separator(),
				heading("Tiles by result"), statusRows,
				new Separator(),
				heading("Only tiles with any of these"), changes,
				new Separator(),
				shown, new HBox(8, previous, next),
				wrapped("Click a tile to see each step (with the Move tool)."));
		content.setPadding(new Insets(10));
		content.getChildren().setAll(new HBox(8, choose, reload), message, controls);
		root.setFitToWidth(true);

		qupath.viewerProperty().addListener((v, o, n) -> load());
		qupath.imageDataProperty().addListener((v, o, n) -> load());
		load();
	}

	Node getNode() {
		return root;
	}

	TileWindow getWindow() {
		return window;
	}

	StringProperty folderProperty() {
		return folder;
	}

	private static Label heading(String text) {
		var label = new Label(text);
		label.setStyle("-fx-font-weight: bold;");
		return label;
	}

	private static Label wrapped(String text) {
		var label = new Label(text);
		label.setWrapText(true);
		return label;
	}

	private void chooseFolder() {
		var current = new File(folder.get());
		var chosen = FileChoosers.promptForDirectory(qupath.getStage(), "Folder written by export_tile_review.py",
				current.isDirectory() ? current : null);
		if (chosen == null)
			return;
		// The folder of a single slide works too
		var path = chosen.toPath();
		if (Files.exists(path.resolve("manifest.json")) && path.getParent() != null)
			path = path.getParent();
		folder.set(path.toString());
		load();
	}

	/** Show the review of the current image, if there is one. */
	void load() {
		unload();
		viewer = qupath.getViewer();
		ImageData<BufferedImage> imageData = viewer == null ? null : viewer.getImageData();
		if (imageData == null) {
			show("Open a slide to review it.");
			return;
		}
		if (folder.get().isBlank()) {
			show("Choose the folder that export_tile_review.py wrote.");
			return;
		}
		var server = imageData.getServer();
		var uris = server.getURIs();
		var file = uris.isEmpty() ? null : GeneralTools.toPath(uris.iterator().next());
		var name = file == null ? server.getMetadata().getName() : file.getFileName().toString();
		int dot = name.lastIndexOf('.');
		var path = Path.of(folder.get(), dot > 0 ? name.substring(0, dot) : name);
		if (!Files.exists(path.resolve("manifest.json"))) {
			show("No review of " + name + " in " + folder.get() + ".");
			return;
		}
		SlideReview review;
		try {
			review = new SlideReview(path);
		} catch (IOException | RuntimeException e) {
			logger.error("Could not read {}", path, e);
			show("Could not read " + path + ": " + e.getMessage());
			return;
		}
		if (review.width != server.getWidth() || review.height != server.getHeight()) {
			show("The review is of a " + review.width + " x " + review.height + " image, but this one is "
					+ server.getWidth() + " x " + server.getHeight() + ", so the tiles would not line up.");
			closeQuietly(review);
			return;
		}
		overlay = new ReviewOverlay(viewer, review, filter);
		viewer.getCustomOverlayLayers().add(overlay);
		viewer.getView().addEventFilter(MouseEvent.ANY, mouse);
		qupath.getStage().addEventFilter(KeyEvent.ANY, keys);
		fillStatuses(review);
		message.setText("");
		message.setManaged(false);
		controls.setVisible(true);
		applyView();
		filterChanged();
	}

	private static void closeQuietly(SlideReview review) {
		try {
			review.close();
		} catch (IOException e) {
			logger.debug("Could not close {}", review.folder, e);
		}
	}

	private void show(String text) {
		message.setText(text);
		message.setManaged(true);
		controls.setVisible(false);
	}

	private void unload() {
		window.hide();
		if (overlay == null)
			return;
		viewer.getCustomOverlayLayers().remove(overlay);
		viewer.getView().removeEventFilter(MouseEvent.ANY, mouse);
		qupath.getStage().removeEventFilter(KeyEvent.ANY, keys);
		overlay.close();
		overlay = null;
		draggingCurtain = false;
	}

	private void fillStatuses(SlideReview review) {
		installing = true;
		filter.statuses.clear();
		statusRows.getChildren().clear();
		var names = review.counts.keySet().stream()
				.sorted(Comparator.comparing((String s) -> !s.equals("kept"))
						.thenComparing(s -> s.startsWith("background"))
						.thenComparing(s -> -review.counts.get(s)))
				.toList();
		for (var status : names) {
			var box = new CheckBox(status);
			box.selectedProperty().addListener((v, o, n) -> {
				if (n)
					filter.statuses.add(status);
				else
					filter.statuses.remove(status);
				filterChanged();
			});
			box.setSelected(!status.startsWith("background"));
			var color = new Rectangle(12, 12, ColorToolsFX.getCachedColor(StatusColors.get(status).getRGB()));
			var gap = new Region();
			HBox.setHgrow(gap, Priority.ALWAYS);
			var row = new HBox(8, color, box, gap, new Label(String.format("%,d", review.counts.get(status))));
			row.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
			statusRows.getChildren().add(row);
		}
		installing = false;
	}

	private void filterChanged() {
		if (installing || overlay == null)
			return;
		var tiles = overlay.review.tiles;
		// Counted among the ticked results, so the number is what ticking the box would show
		changeBoxes.forEach((change, box) -> box.setText(String.format("%s: %,d", change.label,
				tiles.stream().filter(t -> filter.statuses.contains(t.status()) && change.in(t)).count())));
		shown.setText(String.format("%,d of %,d tiles shown", tiles.stream().filter(filter::shows).count(), tiles.size()));
		overlay.repaint();
	}

	private void applyView() {
		if (overlay == null)
			return;
		overlay.showProcessed = processed.isSelected();
		overlay.showOutlines = outlines.isSelected();
		overlay.processedOpacity = opacity.getValue();
		overlay.curtain = curtain.isSelected() ? curtainAt : -1;
		overlay.repaint();
	}

	private void showRaw(boolean raw) {
		if (overlay == null || overlay.hideProcessed == raw)
			return;
		overlay.hideProcessed = raw;
		overlay.repaint();
	}

	private void handleKey(KeyEvent e) {
		if (e.getCode() != KeyCode.BACK_QUOTE)
			return;
		if (e.getEventType() == KeyEvent.KEY_PRESSED)
			showRaw(true);
		else if (e.getEventType() == KeyEvent.KEY_RELEASED)
			showRaw(false);
	}

	private void handleMouse(MouseEvent e) {
		if (overlay == null)
			return;
		double width = viewer.getView().getWidth();
		var type = e.getEventType();
		if (type == MouseEvent.MOUSE_PRESSED) {
			draggingCurtain = curtain.isSelected() && processed.isSelected() && e.getButton() == MouseButton.PRIMARY
					&& Math.abs(e.getX() - curtainAt * width) <= CURTAIN_GRAB_PX;
			if (draggingCurtain)
				e.consume();
		} else if (type == MouseEvent.MOUSE_DRAGGED && draggingCurtain) {
			curtainAt = Math.clamp(e.getX() / width, 0, 1);
			applyView();
			e.consume();
		} else if (type == MouseEvent.MOUSE_RELEASED && draggingCurtain) {
			e.consume();
		} else if (type == MouseEvent.MOUSE_CLICKED) {
			if (draggingCurtain) {
				draggingCurtain = false;
				e.consume();
			} else if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 1 && e.isStillSincePress()
					&& qupath.getToolManager().getSelectedTool() == PathTools.MOVE) {
				var point = viewer.componentPointToImagePoint(e.getX(), e.getY(), null, false);
				var tile = overlay.review.tileAt(point.getX(), point.getY());
				if (tile != null && filter.shows(tile))
					open(tile);
			}
		}
	}

	private void select(ReviewTile tile) {
		if (overlay == null)
			return;
		overlay.selected = tile;
		overlay.repaint();
	}

	private void open(ReviewTile tile) {
		select(tile);
		window.show(overlay.review, viewer.getServer(), tile);
	}

	/** Open the next (1) or previous (-1) tile among those shown, and move the viewer to it. */
	private void step(int direction) {
		if (overlay == null)
			return;
		var tiles = overlay.review.tiles.stream().filter(filter::shows)
				.sorted(Comparator.comparingInt(ReviewTile::row).thenComparingInt(ReviewTile::col))
				.toList();
		if (tiles.isEmpty())
			return;
		int index = direction > 0 ? 0 : tiles.size() - 1;
		var selected = overlay.selected;
		if (selected != null) {
			// The selected tile may have been filtered out: go on from where it was
			int order = selected.row() * overlay.review.columns + selected.col();
			var after = tiles.stream().filter(t -> direction * Integer.compare(
					t.row() * overlay.review.columns + t.col(), order) > 0).toList();
			if (!after.isEmpty())
				index = tiles.indexOf(direction > 0 ? after.getFirst() : after.getLast());
		}
		var tile = tiles.get(index);
		double half = overlay.review.tilePx / 2.0;
		viewer.setCenterPixelLocation(tile.x() + half, tile.y() + half);
		open(tile);
	}

}
