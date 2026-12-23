package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javafx.application.Platform;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.StringProperty;
import javafx.event.EventHandler;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.Slider;
import javafx.scene.control.TextArea;
import javafx.scene.control.TitledPane;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
import javafx.stage.Stage;
import qupath.fx.dialogs.Dialogs;
import qupath.fx.dialogs.FileChoosers;
import qupath.lib.common.GeneralTools;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.prefs.PathPrefs;
import qupath.lib.gui.tools.ColorToolsFX;
import qupath.lib.gui.viewer.QuPathViewer;
import qupath.lib.gui.viewer.tools.PathTools;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;

/**
 * The side tab: finds the review of the open slide, and holds the counts, filters and ways to compare.
 */
class ReviewPane {

	private static final Logger logger = LoggerFactory.getLogger(ReviewPane.class);

	private static final double CURTAIN_GRAB_PX = 8;

	private final StringProperty folder = PathPrefs.createPersistentPreference("tileReviewFolder", "");
	private final StringProperty stampFolder = PathPrefs.createPersistentPreference("tileReviewStamp", "");
	private final StringProperty config = PathPrefs.createPersistentPreference("tileReviewConfig", "");
	private final StringProperty stainReference = PathPrefs.createPersistentPreference("tileReviewStain", "");
	private final BooleanProperty automatic = PathPrefs.createPersistentPreference("tileReviewAutomatic", true);

	private final QuPathGUI qupath;
	private final VBox content = new VBox(8);
	private final ScrollPane root = new ScrollPane(content);
	private final Runnable showTab;
	private final Label message = new Label();
	private final Label progress = new Label();
	private final VBox running = new VBox(6);
	private final Button makeNow = new Button("Make the review");
	private final Button findStamp = new Button("Find the STAMP folder...");
	private final Button findStain = new Button("Choose the stain reference image...");
	private final VBox settingsText = new VBox(4);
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

	private final Button check = new Button("Check random tiles");
	private final Button score = new Button("Score the rules");
	private final Label checked = wrapped("");
	/** Null if the corrections of this slide can't be used; then they are not written either. */
	private Corrections corrections;
	private ReviewTile lastAnswered;
	/** The tiles of the random check while it is going on, otherwise empty. */
	private List<ReviewTile> checking = List.of();

	private StampRunner job;
	/** Increased whenever another review (or none) is wanted, so that one still being read is not shown. */
	private int loading;
	private Path jobSlide;

	private QuPathViewer viewer;
	private ReviewOverlay overlay;

	private final EventHandler<MouseEvent> mouse = this::handleMouse;
	private final EventHandler<KeyEvent> keys = this::handleKey;

	/**
	 * @param showTab brings the tab with this pane to the front
	 */
	ReviewPane(QuPathGUI qupath, Runnable showTab) {
		this.qupath = qupath;
		this.showTab = showTab;
		window = new TileWindow(qupath.getStage(), new TileWindow.Owner() {
			@Override
			public void step(int direction) {
				ReviewPane.this.step(direction);
			}

			@Override
			public void answer(Corrections.Answer answer, boolean goOn) {
				ReviewPane.this.answer(answer, goOn);
			}

			@Override
			public void back() {
				if (overlay != null && lastAnswered != null)
					goTo(lastAnswered);
			}

			@Override
			public void closed() {
				stopChecking();
				select(null);
			}
		});

		var open = new Button("Open slide...");
		open.setOnAction(e -> openSlide());
		var redo = new Button("Redo");
		redo.setOnAction(e -> make());
		makeNow.setOnAction(e -> make());
		findStamp.setOnAction(e -> chooseStamp());
		findStain.setOnAction(e -> chooseStain());
		var cancel = new Button("Cancel");
		cancel.setOnAction(e -> {
			stopJob();
			show("Cancelled.", makeNow);
		});
		var bar = new ProgressBar(ProgressBar.INDETERMINATE_PROGRESS);
		bar.setMaxWidth(Double.MAX_VALUE);
		progress.setWrapText(true);
		running.getChildren().setAll(progress, bar, cancel);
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
				wrapped("Click a tile to see each step and correct it (with the Move tool)."),
				new Separator(),
				heading("Correct the rules"), checked, new HBox(8, check, score));
		check.setOnAction(e -> toggleChecking());
		score.setOnAction(e -> score());
		content.setPadding(new Insets(10));
		content.getChildren().setAll(new HBox(8, open, redo), message, findStamp, findStain, makeNow, running,
				controls, settings());
		for (var node : content.getChildren())
			node.managedProperty().bind(node.visibleProperty());
		root.setFitToWidth(true);

		qupath.viewerProperty().addListener((v, o, n) -> load());
		qupath.imageDataProperty().addListener((v, o, n) -> {
			skipImageTypeQuestion(n);
			load();
		});
		load();
	}

	Node getNode() {
		return root;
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

	private TitledPane settings() {
		var auto = new CheckBox("Make missing reviews when a slide is opened");
		auto.setWrapText(true);
		auto.selectedProperty().bindBidirectional(automatic);
		var stamp = new Button("STAMP folder...");
		stamp.setOnAction(e -> chooseStamp());
		var file = new Button("Config...");
		file.setOnAction(e -> chooseConfig());
		var stain = new Button("Stain reference...");
		stain.setOnAction(e -> chooseStain());
		var reviews = new Button("Reviews folder...");
		reviews.setOnAction(e -> chooseFolder());
		var pane = new TitledPane("Settings", new VBox(8, auto, settingsText,
				new HBox(8, stamp, file), new HBox(8, stain, reviews)));
		pane.setExpanded(false);
		pane.expandedProperty().addListener((v, o, n) -> describeSettings());
		return pane;
	}

	private void describeSettings() {
		var setup = setup();
		settingsText.getChildren().setAll(
				wrapped("STAMP: " + (setup == null ? "not found" : setup.stamp())),
				wrapped("Config: " + (setup == null ? "-" : setup.config())),
				wrapped("Stain reference: " + (setup == null || setup.stainReference() == null
						? "from the config" : setup.stainReference())),
				wrapped("Reviews: " + reviewsFolder()));
	}

	private Path reviewsFolder() {
		return folder.get().isBlank() ? Path.of(System.getProperty("user.home"), "tile-reviews") : Path.of(folder.get());
	}

	/** What to run, or null if STAMP isn't found. */
	private StampRunner.Setup setup() {
		var stamp = stampFolder.get().isBlank() ? null : Path.of(stampFolder.get());
		if (stamp == null || !StampRunner.isStamp(stamp))
			stamp = StampRunner.findStamp();
		if (stamp == null)
			return null;
		return new StampRunner.Setup(stamp,
				isFile(config.get()) ? Path.of(config.get()) : StampRunner.defaultConfig(stamp),
				isFile(stainReference.get()) ? Path.of(stainReference.get()) : null);
	}

	private static boolean isFile(String path) {
		return !path.isBlank() && Files.isRegularFile(Path.of(path));
	}

	private void openSlide() {
		try {
			qupath.openImage(qupath.getViewer(), null, true, false);
		} catch (IOException e) {
			logger.error("Could not open the slide", e);
			show("Could not open the slide: " + e.getMessage());
		}
	}

	private void chooseStamp() {
		var chosen = FileChoosers.promptForDirectory(qupath.getStage(), "STAMP repository", null);
		if (chosen == null)
			return;
		if (!StampRunner.isStamp(chosen.toPath())) {
			Dialogs.showErrorMessage("Tile review", chosen + " has no scripts/export_tile_review.py and .venv. "
					+ "Pull the latest STAMP, and install it with uv sync.");
			return;
		}
		stampFolder.set(chosen.toString());
		settingsChanged();
	}

	private void chooseConfig() {
		var chosen = FileChoosers.promptForFile(qupath.getStage(), "Preprocessing config",
				FileChoosers.createExtensionFilter("YAML", "*.yaml", "*.yml"));
		if (chosen != null) {
			config.set(chosen.toString());
			settingsChanged();
		}
	}

	private void chooseStain() {
		var chosen = FileChoosers.promptForFile(qupath.getStage(), "Stain reference image",
				FileChoosers.createExtensionFilter("Images", "*.png", "*.jpg", "*.jpeg", "*.tif", "*.tiff"));
		if (chosen != null) {
			stainReference.set(chosen.toString());
			settingsChanged();
		}
	}

	private void chooseFolder() {
		var current = reviewsFolder().toFile();
		var chosen = FileChoosers.promptForDirectory(qupath.getStage(), "Folder with the reviews",
				current.isDirectory() ? current : null);
		if (chosen == null)
			return;
		// The folder of a single slide works too
		var path = chosen.toPath();
		if (Files.exists(path.resolve("manifest.json")) && path.getParent() != null)
			path = path.getParent();
		folder.set(path.toString());
		settingsChanged();
	}

	private void settingsChanged() {
		describeSettings();
		stopJob();
		load();
	}

	/**
	 * QuPath asks for the type of every new image, which this workflow doesn't need. Any colour slide opened
	 * without a type is set to H&E, unless making reviews automatically is off.
	 */
	private void skipImageTypeQuestion(ImageData<BufferedImage> imageData) {
		if (imageData == null || !automatic.get() || imageData.getImageType() != ImageData.ImageType.UNSET
				|| !imageData.getServer().isRGB())
			return;
		boolean changed = imageData.isChanged();
		imageData.setImageType(ImageData.ImageType.BRIGHTFIELD_H_E);
		// Not something the user did, so don't ask to save it
		imageData.setChanged(changed);
	}

	/** The file of the image in the viewer, or null if it isn't a local file. */
	private Path currentSlide() {
		var current = qupath.getViewer();
		if (current == null || current.getImageData() == null)
			return null;
		var uris = current.getImageData().getServer().getURIs();
		return uris.isEmpty() ? null : GeneralTools.toPath(uris.iterator().next());
	}

	private static String nameWithoutExtension(Path file) {
		var name = file.getFileName().toString();
		int dot = name.lastIndexOf('.');
		return dot > 0 ? name.substring(0, dot) : name;
	}

	/** Show the review of the current image. If there is none, or it is out of date, make it. */
	void load() {
		load(automatic.get());
	}

	/** @param make whether to make a review that is missing or out of date; false right after making one */
	private void load(boolean make) {
		unload();
		var slide = currentSlide();
		if (job != null && !jobSlide.equals(slide))
			stopJob();
		viewer = qupath.getViewer();
		if (viewer == null || viewer.getImageData() == null) {
			show("Open a slide, or drag one into the window. Its review is made and shown by itself.");
			return;
		}
		if (slide == null) {
			show("Only slides on this computer can be reviewed.");
			return;
		}
		if (job != null) {
			show("");
			return;
		}
		var server = viewer.getImageData().getServer();
		var path = reviewsFolder().resolve(nameWithoutExtension(slide));
		if (!Files.exists(path.resolve("manifest.json"))) {
			missing("This slide has no review yet.", make);
			return;
		}
		// Reading the review takes longer than showing the slide, which shouldn't wait for it
		show("");
		int id = ++loading;
		Thread.ofPlatform().name("tile-review-load").daemon().start(() -> {
			try {
				var review = new SlideReview(path);
				boolean outOfDate = make && isOutOfDate(review);
				Platform.runLater(() -> {
					if (id == loading)
						open(review, outOfDate, make, slide, server, path);
					else
						closeQuietly(review);
				});
			} catch (IOException | RuntimeException e) {
				logger.error("Could not read {}", path, e);
				Platform.runLater(() -> {
					if (id == loading)
						show("Could not read " + path + ": " + e.getMessage(), makeNow);
				});
			}
		});
	}

	private void open(SlideReview review, boolean outOfDate, boolean make, Path slide, ImageServer<?> server, Path path) {
		if (review.width != server.getWidth() || review.height != server.getHeight()
				|| !review.slide.equals(slide.getFileName().toString())) {
			closeQuietly(review);
			missing("The review in " + path + " does not match this slide: it is of " + review.slide + ", "
					+ review.width + " x " + review.height + ".", make);
			return;
		}
		if (outOfDate) {
			closeQuietly(review);
			make();
			return;
		}
		String problem = null;
		try {
			corrections = new Corrections(
					reviewsFolder().resolve("corrections").resolve(nameWithoutExtension(slide)), review);
		} catch (IOException e) {
			logger.warn("Corrections are off for {}", slide, e);
			problem = "Corrections are off: " + e.getMessage();
		}
		check.setDisable(corrections == null);
		overlay = new ReviewOverlay(viewer, review, filter);
		overlay.corrections = corrections;
		viewer.getCustomOverlayLayers().add(overlay);
		viewer.getView().addEventFilter(MouseEvent.ANY, mouse);
		qupath.getStage().addEventFilter(KeyEvent.ANY, keys);
		fillStatuses(review);
		var texts = new ArrayList<>(review.warnings);
		if (problem != null)
			texts.add(problem);
		show(String.join("\n", texts));
		describeCorrections();
		findStain.setVisible(review.warnings.stream().anyMatch(w -> w.contains("stain reference")));
		controls.setVisible(true);
		applyView();
		filterChanged();
		showTab.run();
	}

	/** Reviews made by hand have no tag, and are left as they are. */
	private boolean isOutOfDate(SlideReview review) {
		var setup = setup();
		if (review.tag.isEmpty() || setup == null)
			return false;
		try {
			return !review.tag.equals(setup.tag());
		} catch (IOException e) {
			logger.warn("Could not check if the review is out of date", e);
			return false;
		}
	}

	private void missing(String text, boolean make) {
		if (make)
			make();
		else
			show(text, makeNow);
	}

	/** Make the review of the current slide in the background, then show it. */
	private void make() {
		var slide = currentSlide();
		if (slide == null)
			return;
		stopJob();
		unload();
		showTab.run();
		var setup = setup();
		if (setup == null) {
			show("STAMP was not found on this computer. It makes the review.", findStamp);
			return;
		}
		var runner = new StampRunner();
		job = runner;
		jobSlide = slide;
		progress.setText("Starting STAMP");
		show("");
		var outDir = reviewsFolder();
		Thread.ofPlatform().name("tile-review-stamp").daemon().start(() -> {
			String error;
			try {
				Files.createDirectories(outDir);
				error = runner.run(setup, slide, outDir, setup.tag(), text -> Platform.runLater(() -> {
					if (job == runner)
						progress.setText(text);
				}));
			} catch (IOException | RuntimeException e) {
				logger.error("Could not make the review of {}", slide, e);
				error = e.toString();
			}
			var problem = error;
			Platform.runLater(() -> {
				if (job != runner)
					return;
				job = null;
				if (problem == null)
					load(false);
				else
					show("STAMP could not process this slide:\n" + problem, makeNow);
			});
		});
	}

	private void stopJob() {
		if (job != null)
			job.cancel();
		job = null;
	}

	private static void closeQuietly(SlideReview review) {
		try {
			review.close();
		} catch (IOException e) {
			logger.debug("Could not close {}", review.folder, e);
		}
	}

	/** Show a message and the buttons that help with it, instead of the controls. */
	private void show(String text, Button... buttons) {
		message.setText(text);
		message.setVisible(!text.isEmpty());
		for (var button : List.of(makeNow, findStamp, findStain))
			button.setVisible(List.of(buttons).contains(button));
		running.setVisible(job != null);
		controls.setVisible(false);
	}

	private void unload() {
		loading++;
		window.hide();
		stopChecking();
		corrections = null;
		lastAnswered = null;
		window.setLast("");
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
				if (tile != null && filter.shows(tile) && checking.isEmpty())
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
		window.show(overlay.review, viewer.getServer(), tile, corrections, isBlind(tile));
	}

	/** In the random check, the rules' decision shows once the tile has an answer. */
	private boolean isBlind(ReviewTile tile) {
		return !checking.isEmpty() && corrections.get(tile) == null;
	}

	private void answer(Corrections.Answer answer, boolean goOn) {
		if (overlay == null || corrections == null || overlay.selected == null)
			return;
		var tile = overlay.selected;
		boolean first = isBlind(tile);
		try {
			corrections.set(tile, answer);
		} catch (IOException e) {
			logger.error("Could not save the correction", e);
			Dialogs.showErrorMessage("Tile review", "The correction was not saved: " + e.getMessage());
			return;
		}
		lastAnswered = tile;
		window.setLast(answer == null ? "" : "Last: " + answer.verdict().id()
				+ (answer.reason() == null ? "" : ", " + answer.reason()) + "  (Backspace to go back)");
		describeCorrections();
		if (first && answer != null && goOn)
			nextUnanswered();
		else if (!checking.isEmpty())
			open(tile);
		else if (answer != null && goOn && hasNext())
			step(1);
		else
			window.describe();
		if (overlay != null)
			overlay.repaint();
	}

	private boolean hasNext() {
		int order = order(overlay.selected);
		return overlay.review.tiles.stream().anyMatch(t -> order(t) > order && filter.shows(t));
	}

	/** Position in the grid, row by row. */
	private int order(ReviewTile tile) {
		return tile.row() * overlay.review.columns + tile.col();
	}

	private void toggleChecking() {
		if (!checking.isEmpty()) {
			window.hide();
			stopChecking();
			select(null);
			return;
		}
		if (overlay == null || corrections == null)
			return;
		try {
			checking = corrections.sample();
		} catch (IOException e) {
			logger.error("Could not save the random check", e);
			Dialogs.showErrorMessage("Tile review", "The random check could not be saved: " + e.getMessage());
			return;
		}
		check.setText("Stop checking");
		overlay.blind = true;
		describeCorrections();
		nextUnanswered();
	}

	private void stopChecking() {
		if (checking.isEmpty())
			return;
		checking = List.of();
		check.setText("Check random tiles");
		if (overlay != null) {
			overlay.blind = false;
			overlay.repaint();
		}
		describeCorrections();
	}

	private void nextUnanswered() {
		var tile = checking.stream().filter(t -> corrections.get(t) == null).findFirst().orElse(null);
		if (tile == null) {
			window.hide();
			stopChecking();
			select(null);
			checked.setText("The random check of this slide is done. " + checked.getText());
		} else {
			goTo(tile);
		}
	}

	private void describeCorrections() {
		if (corrections == null) {
			checked.setText("");
			return;
		}
		var text = String.format("%,d tiles answered on this slide.", corrections.count());
		if (!checking.isEmpty()) {
			long done = checking.stream().filter(t -> corrections.get(t) != null).count();
			text = String.format("Random check: %d of %d done. The results are hidden until you answer.",
					done, checking.size());
		}
		checked.setText(text);
	}

	/** Score the rules on every corrected slide, and show the report. */
	private void score() {
		var setup = setup();
		if (setup == null) {
			show("STAMP was not found on this computer. It makes the report.", findStamp);
			return;
		}
		score.setDisable(true);
		var reviews = reviewsFolder();
		Thread.ofPlatform().name("tile-review-score").daemon().start(() -> {
			String text;
			try {
				text = StampRunner.score(setup.stamp(), reviews);
			} catch (IOException e) {
				logger.error("Could not score the rules", e);
				text = e.toString();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
			var report = text;
			Platform.runLater(() -> {
				score.setDisable(false);
				var area = new TextArea(report);
				area.setEditable(false);
				area.setStyle("-fx-font-family: monospace;");
				var stage = new Stage();
				stage.initOwner(qupath.getStage());
				stage.setTitle("Score of the tile rules");
				stage.setScene(new Scene(area, 760, 560));
				stage.show();
			});
		});
	}

	private void goTo(ReviewTile tile) {
		double half = overlay.review.tilePx / 2.0;
		viewer.setCenterPixelLocation(tile.x() + half, tile.y() + half);
		open(tile);
	}

	/** Open the next (1) or previous (-1) tile among those shown, and move the viewer to it. */
	private void step(int direction) {
		if (overlay == null)
			return;
		if (!checking.isEmpty()) {
			int at = checking.indexOf(overlay.selected) + direction;
			if (at >= 0 && at < checking.size())
				goTo(checking.get(at));
			return;
		}
		var tiles = overlay.review.tiles.stream().filter(filter::shows)
				.sorted(Comparator.comparingInt(ReviewTile::row).thenComparingInt(ReviewTile::col))
				.toList();
		if (tiles.isEmpty())
			return;
		int index = direction > 0 ? 0 : tiles.size() - 1;
		var selected = overlay.selected;
		if (selected != null) {
			// The selected tile may have been filtered out: go on from where it was
			int order = order(selected);
			var after = tiles.stream().filter(t -> direction * Integer.compare(order(t), order) > 0).toList();
			if (!after.isEmpty())
				index = tiles.indexOf(direction > 0 ? after.getFirst() : after.getLast());
		}
		var tile = tiles.get(index);
		goTo(tile);
	}

}
