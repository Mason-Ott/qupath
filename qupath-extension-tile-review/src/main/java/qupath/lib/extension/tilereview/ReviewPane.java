package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.imageio.ImageIO;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javafx.application.Platform;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.IntegerProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.property.StringProperty;
import javafx.embed.swing.SwingFXUtils;
import javafx.event.EventHandler;
import javafx.geometry.Insets;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.Slider;
import javafx.scene.control.TextInputControl;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.control.TextArea;
import javafx.scene.control.TitledPane;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.GridPane;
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

	/** How far from the curtain a press still grabs it. */
	private static final double CURTAIN_GRAB_PX = 10;

	/** What the slide shows. */
	private enum Compare {
		RAW("Raw", "The slide as it is"),
		PROCESSED("Processed", "The processed tiles over the slide"),
		SPLIT("Split", "Raw on the left of a line, processed on the right");

		final String label;
		final String tip;

		Compare(String label, String tip) {
			this.label = label;
			this.tip = tip;
		}
	}

	private final StringProperty folder = PathPrefs.createPersistentPreference("tileReviewFolder", "");
	private final StringProperty stampFolder = PathPrefs.createPersistentPreference("tileReviewStamp", "");
	private final StringProperty config = PathPrefs.createPersistentPreference("tileReviewConfig", "");
	private final StringProperty stainReference = PathPrefs.createPersistentPreference("tileReviewStain", "");
	/** Where the last slide was, to find the others of the to-do list. */
	private final StringProperty slidesFolder = PathPrefs.createPersistentPreference("tileReviewSlides", "");
	/** The list of issues to add flags to, if not the one beside the reviews. */
	private final StringProperty issues = PathPrefs.createPersistentPreference("tileReviewIssues", "");
	/** How many of the slides after the open one to make reviews of ahead of time. */
	private final IntegerProperty ahead = PathPrefs.createPersistentPreference("tileReviewAhead", 3);
	private final BooleanProperty automatic = PathPrefs.createPersistentPreference("tileReviewAutomatic", true);

	private final QuPathGUI qupath;
	/** Its second slide is only for comparing: the review stays with the slide it is compared with. */
	private final SlideCompare slides;
	private final VBox content = new VBox(8);
	private final ScrollPane root = new ScrollPane(new SelectableText(content));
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
	private final ObjectProperty<Compare> compare = new SimpleObjectProperty<>(Compare.PROCESSED);
	/** What the ` key goes back to from the raw slide. */
	private Compare beforeRaw = Compare.PROCESSED;
	private boolean backQuoteDown;
	private final Label compareText = wrapped("");
	private final CheckBox outlines = new CheckBox("Outlines");
	private final Slider opacity = new Slider(0, 1, 1);
	private final Label loadingText = wrapped("");
	private final Button loadingButton = new Button("Stop");
	private final Map<TileFilter.Change, CheckBox> changeBoxes = new EnumMap<>(TileFilter.Change.class);

	private final TileFilter filter = new TileFilter();
	private final TileWindow window;
	private double curtainAt = 0.5;
	private boolean draggingCurtain;
	/** Set while the mouse is over the curtain, which then has a cursor that says it can be dragged. */
	private boolean overCurtain;
	private Cursor cursorBeforeCurtain;
	private boolean installing;

	/** Show the user's version (true) or the rules'. */
	private final BooleanProperty mine = new SimpleBooleanProperty(true);
	private final Label mineText = wrapped("");
	private final Slider least = new Slider(0, 100, 0);
	private final Slider cutoff = new Slider(180, 250, 220);
	private final Label leastText = new Label();
	private final Label cutoffText = new Label();
	private final Label tried = wrapped("");
	private final VBox thresholds = new VBox(6);
	private final Map<String, Label> statusCounts = new HashMap<>();
	private Decisions decisions;

	private final Button check = new Button("Check random tiles");
	private final Button score = new Button("Score the rules");
	private final Label checked = wrapped("");
	/** Null if the corrections of this slide can't be used; then they are not written either. */
	private Corrections corrections;
	private ReviewTile lastDone;
	/** The tiles of the random check or the to-do list while it is going on, otherwise empty. */
	private List<ReviewTile> checking = List.of();

	private final VBox todoBox = new VBox(6);
	private final Label todoText = wrapped("");
	private final Button todoButton = new Button();
	/** Null if there is no list. */
	private TodoList todo;
	/** When the list that was read last was written, or null. */
	private FileTime todoTime;
	/** Whether {@link #checking} has the tiles of the to-do list instead of the random check. */
	private boolean doingTodo;
	/** The slide being opened to go on with the list, or null. */
	private Path todoSlide;

	private SlideListWindow slideList;
	private DuplicatesWindow duplicates;
	private StampRunner job;
	/** Making reviews ahead, or null. */
	private Preparer preparer;
	private final Label preparing = wrapped("");
	/** The slide, what was found, and what is noted. */
	private final Label summary = wrapped("");
	/** Increased whenever another review (or none) is wanted, so that one still being read is not shown. */
	private int loading;
	/** Whether a review is being read in the background. */
	private boolean reading;
	private Path jobSlide;

	private QuPathViewer viewer;
	/** The image the review was loaded for. */
	private ImageData<BufferedImage> loadedData;
	private ReviewOverlay overlay;

	private final EventHandler<MouseEvent> mouse = this::handleMouse;
	private final EventHandler<KeyEvent> keys = this::handleKey;

	/**
	 * @param showTab brings the tab with this pane to the front
	 */
	ReviewPane(QuPathGUI qupath, SlideCompare slides, Runnable showTab) {
		this.qupath = qupath;
		this.slides = slides;
		this.showTab = showTab;
		window = new TileWindow(qupath.getStage(), mine, new TileWindow.Owner() {
			@Override
			public void step(int direction) {
				ReviewPane.this.step(direction);
			}

			@Override
			public void saved() {
				marksSaved();
			}

			@Override
			public void done() {
				ReviewPane.this.done();
			}

			@Override
			public void back() {
				if (overlay != null && lastDone != null)
					goTo(lastDone);
			}

			@Override
			public void closed() {
				stopChecking();
				select(null);
			}
		});

		var open = new Button("Open slide...");
		open.setOnAction(e -> openSlide());
		var redo = new Button("Remake review");
		redo.setTooltip(new Tooltip("Run STAMP on this slide again. Your marks and notes are kept."));
		redo.setOnAction(e -> make());
		var help = new Button("?");
		help.setTooltip(new Tooltip("Keys and clicks"));
		help.setOnAction(e -> showShortcuts());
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

		outlines.setSelected(true);
		outlines.selectedProperty().addListener((v, o, n) -> applyView());
		opacity.valueProperty().addListener((v, o, n) -> applyView());
		compare.addListener((v, o, n) -> {
			if (n != Compare.RAW)
				beforeRaw = n;
			applyView();
		});
		var fade = new HBox(8, new Label("Fade"), opacity);
		fade.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
		fade.disableProperty().bind(compare.isEqualTo(Compare.RAW));
		HBox.setHgrow(opacity, Priority.ALWAYS);
		loadingButton.setOnAction(e -> {
			if (overlay == null)
				return;
			if (overlay.isStopped())
				overlay.resumeLoading();
			else
				overlay.stopLoading();
			describeLoading();
		});
		loadingButton.setTooltip(new Tooltip("Stop reading the sharp tile pictures, or go on with it. "
				+ "Tiles not read yet are shown from the blurry overview."));
		var loadingGap = new Region();
		HBox.setHgrow(loadingGap, Priority.ALWAYS);
		HBox.setHgrow(loadingText, Priority.SOMETIMES);
		var loading = new HBox(8, loadingText, loadingGap, loadingButton);
		loading.setAlignment(javafx.geometry.Pos.CENTER_LEFT);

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

		summary.setStyle("-fx-font-size: 1.1em;");
		var hint = wrapped("Click a tile to see each step and correct it (with the Move tool).");
		var tryOthers = section("Try other thresholds", "tileReviewShowThresholds", false, thresholds);
		tryOthers.visibleProperty().bind(thresholds.visibleProperty());
		tryOthers.managedProperty().bind(thresholds.visibleProperty());
		controls.getChildren().setAll(summary,
				section("View", "tileReviewShowView", true, versions(), mineText, compareToggle(), compareText, fade,
						outlines, loading),
				section("Filter tiles", "tileReviewShowFilter", true, statusRows,
						heading("Only tiles with any of these"), changes, shown, new HBox(8, previous, next), hint),
				tryOthers,
				section("Correct the rules", "tileReviewShowCorrect", true, checked, new HBox(8, check, score)));
		buildThresholds();
		mine.addListener((v, o, n) -> versionChanged());
		check.setOnAction(e -> toggleChecking());
		score.setOnAction(e -> score());
		content.setPadding(new Insets(10));
		todoButton.setOnAction(e -> toggleTodo());
		todoButton.managedProperty().bind(todoButton.visibleProperty());
		todoBox.getChildren().setAll(heading("Tiles to check"), todoText, todoButton);
		content.getChildren().setAll(new HBox(8, open, redo, help), todoBox, message, findStamp, findStain, makeNow, running,
				controls, preparing, settings());
		preparing.visibleProperty().bind(preparing.textProperty().isNotEmpty());
		for (var node : content.getChildren())
			node.managedProperty().bind(node.visibleProperty());
		root.setFitToWidth(true);

		applyView();
		// Off while two slides are compared, and back after
		slides.activeProperty().addListener((v, o, n) -> load());
		// A dataset has its own reviews folder and lists
		qupath.projectProperty().addListener((v, o, n) -> settingsChanged());
		qupath.viewerProperty().addListener((v, o, n) -> viewerChanged());
		qupath.imageDataProperty().addListener((v, o, n) -> {
			skipImageTypeQuestion(n);
			viewerChanged();
		});
		load();
	}

	private Node versions() {
		var row = new HBox(8, versionToggle(mine), new Label("switch with X"));
		row.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
		return row;
	}

	/** Buttons to show the raw slide, the processed tiles, or both with a line between them. */
	private Node compareToggle() {
		var group = new ToggleGroup();
		var row = new HBox();
		for (var choice : Compare.values()) {
			var button = new ToggleButton(choice.label);
			button.setTooltip(new Tooltip(choice.tip + ". The ` key switches to the raw slide and back."));
			button.setUserData(choice);
			button.setToggleGroup(group);
			button.setFocusTraversable(false);
			button.setSelected(choice == compare.get());
			row.getChildren().add(button);
		}
		group.selectedToggleProperty().addListener((v, o, n) -> {
			if (n == null)
				o.setSelected(true);
			else
				compare.set((Compare)n.getUserData());
		});
		compare.addListener((v, o, n) -> group.getToggles().stream()
				.filter(t -> t.getUserData() == n).findFirst().ifPresent(t -> t.setSelected(true)));
		return row;
	}

	/** Two buttons to choose the rules' or the user's version. */
	static Node versionToggle(BooleanProperty mine) {
		var group = new ToggleGroup();
		var rules = new ToggleButton("Rules");
		var own = new ToggleButton("Mine");
		rules.setTooltip(new Tooltip("What the current settings do"));
		own.setTooltip(new Tooltip("The same, with your corrected marks"));
		for (var button : List.of(rules, own)) {
			button.setToggleGroup(group);
			button.setFocusTraversable(false);
		}
		(mine.get() ? own : rules).setSelected(true);
		group.selectedToggleProperty().addListener((v, o, n) -> {
			if (n == null)
				o.setSelected(true);
			else
				mine.set(n == own);
		});
		mine.addListener((v, o, n) -> (n ? own : rules).setSelected(true));
		return new HBox(rules, own);
	}

	private void buildThresholds() {
		cutoff.setMajorTickUnit(5);
		cutoff.setMinorTickCount(0);
		cutoff.setSnapToTicks(true);
		least.valueProperty().addListener((v, o, n) -> thresholdsChanged());
		cutoff.valueProperty().addListener((v, o, n) -> thresholdsChanged());
		least.setTooltip(new Tooltip("In the config: min_tissue_after_masking"));
		cutoff.setTooltip(new Tooltip("In the config: background_cutoff. A pixel at least this bright (0-255) is glass."));
		var reset = new Button("Back to the config");
		reset.setOnAction(e -> resetThresholds());
		var note = wrapped("Background tiles that got no image stay dropped at any threshold.");
		thresholds.getChildren().setAll(leastText, least, cutoffText, cutoff, tried, reset, note);
		for (var node : List.of(cutoffText, cutoff, thresholds))
			node.managedProperty().bind(node.visibleProperty());
	}

	private void resetThresholds() {
		installing = true;
		least.setValue(100 * decisions.configLeast());
		cutoff.setValue(decisions.configCutoff());
		installing = false;
		thresholdsChanged();
	}

	private void thresholdsChanged() {
		if (installing || decisions == null)
			return;
		// Whole percents and the review's own cutoffs, but exactly the config's when at or next to them
		double share = Math.round(least.getValue()) / 100.0;
		if (Math.abs(share - decisions.configLeast()) < 0.005)
			share = decisions.configLeast();
		int grey = overlay.review.cutoffs.stream()
				.min(Comparator.comparingDouble(c -> Math.abs(c - cutoff.getValue()))).orElse(decisions.configCutoff());
		decisions.setThresholds(share, grey);
		leastText.setText(String.format("Least tissue to keep a tile: %.0f%%", 100 * share)
				+ (share == decisions.configLeast() ? " (config)" : ""));
		cutoffText.setText("Glass is brighter than: " + grey + (grey == decisions.configCutoff() ? " (config)" : ""));
		decisionsChanged();
	}

	private void versionChanged() {
		if (decisions == null)
			return;
		decisions.setMine(mine.get());
		overlay.mine = mine.get();
		decisionsChanged();
	}

	/** Show the tiles' results again, after something they depend on changed. */
	private void decisionsChanged() {
		describeSummary();
		var counts = decisions.counts();
		statusCounts.forEach((status, label) -> label.setText(String.format("%,d", counts.getOrDefault(status, 0))));
		int before = overlay.review.counts.getOrDefault(Corrections.KEPT, 0);
		tried.setText(String.format("Kept: %,d (%,d in the review). Tiles with another result: %,d.",
				counts.getOrDefault(Corrections.KEPT, 0), before, decisions.changed()));
		int own = corrections == null ? 0 : corrections.count();
		mineText.setText(own == 0 ? "No tiles corrected yet, so both are the same."
				: mine.get() ? String.format("Tiles with your marks: %,d.", own) : "What the settings do, without your marks.");
		window.setTried(decisions.isConfig() ? null : decisions);
		filterChanged();
	}

	/** The marks of the selected tile were saved or removed. */
	private void marksSaved() {
		if (todo != null && overlay != null && overlay.selected != null && corrections != null) {
			todo.setDone(slideName(), overlay.selected.key(), corrections.hasMask(overlay.selected));
			describeTodo();
		}
		describeCorrections();
		if (overlay == null || overlay.selected == null)
			return;
		try {
			decisions.setCorrected(overlay.selected,
					Decisions.readCorrected(overlay.review, corrections, overlay.selected));
		} catch (IOException e) {
			logger.warn("Could not read the marks of {}", overlay.selected.key(), e);
		}
		overlay.marksChanged(overlay.selected);
		decisionsChanged();
	}

	/** Find out in the background what the marks made earlier change. */
	private void readCorrected() {
		if (corrections == null || corrections.count() == 0)
			return;
		var review = overlay.review;
		var from = corrections;
		var to = decisions;
		Thread.ofPlatform().name("tile-review-marks").daemon().start(() -> {
			var found = new HashMap<ReviewTile, Double>();
			for (var tile : review.tiles) {
				if (!from.hasMask(tile))
					continue;
				try {
					found.put(tile, Decisions.readCorrected(review, from, tile));
				} catch (IOException | RuntimeException e) {
					logger.warn("Could not read the marks of {}", tile.key(), e);
				}
			}
			Platform.runLater(() -> {
				if (decisions != to)
					return;
				to.setCorrected(found);
				decisionsChanged();
			});
		});
	}

	Node getNode() {
		return root;
	}

	/** A part of the tab that can be folded away, and stays as it was left. */
	private static TitledPane section(String title, String preference, boolean open, Node... content) {
		var pane = new TitledPane(title, new VBox(8, content));
		BooleanProperty expanded = PathPrefs.createPersistentPreference(preference, open);
		pane.setAnimated(false);
		pane.setExpanded(expanded.get());
		pane.expandedProperty().addListener((v, o, n) -> expanded.set(n));
		return pane;
	}

	private void showShortcuts() {
		var keys = new String[][] {
				{"On the slide", ""},
				{"Click a tile (Move tool)", "See each step and correct it"},
				{"`", "Switch between the raw slide and the processed tiles"},
				{"X", "Switch between the rules' result and yours"},
				{"In the tile window", ""},
				{"Left, right", "Change the picture"},
				{"Up, down", "Previous and next tile"},
				{"Enter or M", "Save the marks shown, the rules' or yours: next tile"},
				{"Backspace", "Back to the last tile"},
				{"B, C, F", "Mark as black pen, coloured pen, fold"},
				{"N", "Mark as other not tissue"},
				{"W, P, E, H", "Wand, pen, eraser, move"},
				{"V (hold)", "Hide the marks"},
				{"Ctrl + scroll", "Size of the tool"},
				{"Ctrl + Z", "Undo"},
				{"Space (hold)", "See the raw tile"},
				{"+, -, 0", "Zoom in, out, or show the whole tile"}};
		var grid = new GridPane();
		grid.setHgap(16);
		grid.setVgap(6);
		int row = 0;
		for (var key : keys) {
			if (key[1].isEmpty())
				grid.add(heading(key[0]), 0, row++, 2, 1);
			else
				grid.addRow(row++, new Label(key[0]), new Label(key[1]));
		}
		grid.setPadding(new Insets(12));
		var stage = new Stage();
		stage.initOwner(qupath.getStage());
		stage.setTitle("Keys and clicks");
		stage.setScene(new Scene(grid));
		stage.show();
	}

	/** The slide, how many tiles are kept and checked, and what is flagged. */
	private void describeSummary() {
		var slide = currentSlide();
		if (overlay == null || decisions == null || slide == null)
			return;
		var name = nameWithoutExtension(slide);
		var text = String.format("%s\n%,d of %,d tiles kept", name,
				decisions.counts().getOrDefault(Corrections.KEPT, 0), overlay.review.tiles.size());
		if (corrections != null && corrections.count() > 0)
			text += String.format(" · %,d checked", corrections.count());
		try {
			var flags = Flags.noted(reviewsFolder(), name);
			if (!flags.isEmpty())
				text += "\nFlagged: " + String.join(", ", flags);
		} catch (IOException e) {
			logger.debug("Could not read the notes of {}", name, e);
		}
		summary.setText(text);
	}

	private void stopPreparing() {
		if (preparer != null)
			preparer.stop();
		preparer = null;
		preparing.setText("");
	}

	/** Make the reviews of the next few slides that lack one, in the background. */
	private void prepareAhead() {
		int most = ahead.get();
		var slide = currentSlide();
		// Not in a dataset from someone else, whose slides have their reviews
		if (most <= 0 || !automatic.get() || preparer != null || job != null || slide == null || datasetFolder() != null)
			return;
		var setup = setup();
		if (setup == null)
			return;
		var reviews = reviewsFolder();
		var listed = todo;
		var run = new Preparer();
		preparer = run;
		Thread.ofPlatform().name("tile-review-ahead").daemon().start(() -> {
			try {
				var next = new ArrayList<Path>();
				// The slides on the list of tiles to check come first
				if (listed != null) {
					for (var name : listed.open()) {
						var file = findSlide(name);
						if (file != null && !file.equals(slide))
							next.add(file);
					}
				}
				SlideList.slideFiles(slide.getParent()).stream()
						.filter(f -> f.getFileName().toString().compareTo(slide.getFileName().toString()) > 0)
						.filter(f -> !next.contains(f) && f.toFile().length() > 0)
						.forEach(next::add);
				var tag = setup.tag();
				var wanted = Preparer.wanted(reviews, next, tag, most);
				run.run(setup, reviews, wanted, tag,
						done -> Platform.runLater(() -> {
							if (preparer == run)
								preparing.setText(String.format("Preparing the next slides: %d of %d done.", done,
										wanted.size()));
						}),
						made -> Platform.runLater(() -> {
							// Opened while it was being made
							if (made.equals(currentSlide()) && overlay == null && job == null)
								load(false);
						}));
			} catch (IOException | RuntimeException e) {
				logger.warn("Could not prepare the next slides", e);
			}
			Platform.runLater(() -> {
				if (preparer != run)
					return;
				preparer = null;
				preparing.setText("");
			});
		});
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
		var list = new Button("Issues list...");
		list.setTooltip(new Tooltip("The list that flagged slides are added to. Without one chosen: " + Flags.LIST
				+ " in or beside the reviews folder."));
		list.setOnAction(e -> {
			var chosen = FileChoosers.promptForFile(qupath.getStage(), "List of issues",
					FileChoosers.createExtensionFilter("Markdown", "*.md"));
			if (chosen != null) {
				issues.set(chosen.toString());
				describeSettings();
			}
		});
		var convert = new Button("Make slide folders");
		convert.setTooltip(new Tooltip("Put each slide's tiling and marks together in one folder, as two files: "
				+ SlideFolder.TILING + " and " + SlideFolder.WORK + ". The old marks are kept too."));
		convert.setOnAction(e -> convertReviews(convert));
		var count = new ComboBox<Integer>();
		count.getItems().setAll(0, 1, 3, 5, 10);
		count.setValue(ahead.get());
		count.valueProperty().addListener((v, o, n) -> {
			ahead.set(n);
			stopPreparing();
			if (overlay != null)
				prepareAhead();
		});
		var countRow = new HBox(8, new Label("Prepare the next"), count, new Label("slides ahead"));
		countRow.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
		var pane = new TitledPane("Settings", new VBox(8, auto, countRow, settingsText,
				new HBox(8, stamp, file), new HBox(8, stain, reviews), new HBox(8, list, convert)));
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
				wrapped("Reviews: " + reviewsFolder()),
				wrapped("Issues list: " + (issuesList() == null ? "none, notes only"
						: issuesList())));
	}

	private Path reviewsFolder() {
		// An exported dataset that is open as a project has its own
		var dataset = datasetFolder();
		if (dataset != null)
			return dataset;
		return folder.get().isBlank() ? Path.of(System.getProperty("user.home"), "tile-reviews") : Path.of(folder.get());
	}

	/** The slide folders of the open project, if it is an exported dataset, or else null. */
	private Path datasetFolder() {
		var project = qupath.getProject();
		var path = project == null ? null : project.getPath();
		return path == null ? null : DatasetExport.slideFolders(path.getParent());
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
			qupath.openImage(reviewViewer(), null, true, false);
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
		if (SlideFolder.hasReview(path) && path.getParent() != null)
			path = path.getParent();
		folder.set(path.toString());
		settingsChanged();
	}

	/** The list of issues to add flags to, or null. */
	private Path issuesList() {
		return Flags.list(reviewsFolder(), datasetFolder() != null ? "" : issues.get());
	}

	/** Open the window with the slides that look like each other. */
	void showDuplicates() {
		if (duplicates == null) {
			duplicates = new DuplicatesWindow(qupath.getStage(), this::reviewsFolder,
					() -> slidesFolder.get().isBlank() ? null : Path.of(slidesFolder.get()), (first, second) -> {
						if (slides.isActive())
							slides.stop(true);
						openFile(first);
						var viewer = reviewViewer();
						if (viewer != null && viewer.getImageData() != null)
							slides.start(viewer, second);
					});
		}
		duplicates.show();
	}

	/** Open the window with the table of slides. */
	void showSlides() {
		if (slideList == null) {
			slideList = new SlideListWindow(qupath.getStage(), this::reviewsFolder,
					() -> slidesFolder.get().isBlank() ? null : Path.of(slidesFolder.get()), this::openFile, () -> {
						var chosen = FileChoosers.promptForDirectory(qupath.getStage(), "Folder with the slides", null);
						if (chosen != null)
							slidesFolder.set(chosen.toString());
					}, this::exportDataset, this::showDuplicates);
		}
		slideList.show();
	}

	/** Ask where to, and export these slides in the background. */
	private void exportDataset(List<SlideList.Entry> entries, boolean everything) {
		if (entries.isEmpty()) {
			Dialogs.showInfoNotification("Tile review", "Select the slides to export first.");
			return;
		}
		var chosen = FileChoosers.promptForDirectory(qupath.getStage(), "Empty folder to export into", null);
		if (chosen == null)
			return;
		var to = chosen.toPath();
		long bytes = 0;
		for (var entry : entries) {
			if (entry.file() != null && !Files.exists(to.resolve(DatasetExport.SLIDES).resolve(entry.name())
					.resolve(entry.file().getFileName().toString())))
				bytes += entry.file().toFile().length();
		}
		long free = to.toFile().getUsableSpace();
		if (bytes > free) {
			Dialogs.showErrorMessage("Export dataset", String.format(
					"The slides need about %.0f GB and there is %.0f GB free there.", bytes / 1e9, free / 1e9));
			return;
		}
		var list = issuesList();
		var whole = new CheckBox("Include the whole list of issues, with what it says about other slides");
		whole.setSelected(everything && list != null);
		whole.setDisable(list == null);
		var text = wrapped(String.format("%,d slides, about %.1f GB, into %s.\nThe original file names and other "
				+ "personal details are removed from the copies.", entries.size(), bytes / 1e9, to));
		var box = new VBox(10, text, whole);
		box.setPrefWidth(440);
		if (!Dialogs.showConfirmDialog("Export dataset", box))
			return;

		var cancelled = new AtomicBoolean();
		var status = wrapped("Starting");
		var bar = new ProgressBar(ProgressBar.INDETERMINATE_PROGRESS);
		bar.setMaxWidth(Double.MAX_VALUE);
		var button = new Button("Cancel");
		var stage = new Stage();
		stage.initOwner(qupath.getStage());
		stage.setTitle("Exporting");
		var pane = new VBox(8, status, bar, button);
		pane.setPadding(new Insets(12));
		stage.setScene(new Scene(pane, 420, 130));
		button.setOnAction(e -> cancelled.set(true));
		stage.setOnCloseRequest(e -> cancelled.set(true));
		stage.show();

		var reviews = reviewsFolder();
		var include = whole.isSelected() ? list : null;
		Thread.ofPlatform().name("tile-review-export").start(() -> {
			String result;
			try {
				var problems = DatasetExport.export(reviews, entries, to, include, cancelled::get,
						s -> Platform.runLater(() -> status.setText(s)));
				result = "Exported to " + to + (problems.isEmpty() ? "."
						: ".\n\nNot everything could be exported:\n" + String.join("\n",
								problems.subList(0, Math.min(15, problems.size())))
								+ (problems.size() > 15 ? "\nand " + (problems.size() - 15) + " more" : ""));
			} catch (InterruptedIOException e) {
				result = "Stopped. Export into the same folder again to go on.";
			} catch (IOException | RuntimeException e) {
				logger.error("Could not export to {}", to, e);
				result = "The export failed: " + e.getMessage();
			}
			var message = result;
			Platform.runLater(() -> {
				stage.close();
				Dialogs.showMessageDialog("Export dataset", message);
			});
		});
	}

	private void openFile(Path slide) {
		try {
			qupath.openImage(reviewViewer(), slide.toString());
			qupath.getStage().toFront();
		} catch (IOException e) {
			logger.error("Could not open {}", slide, e);
			Dialogs.showErrorMessage("Tile review", "Could not open " + slide.getFileName() + ": " + e.getMessage());
		}
	}

	/** Ask what is wrong with the open slide, and write it down. */
	void flagSlide() {
		var path = currentSlide();
		if (path == null) {
			Dialogs.showInfoNotification("Tile review", "Open a slide to flag it.");
			return;
		}
		var slide = nameWithoutExtension(path);
		var second = slides.isActive() ? slides.second() : null;
		var other = "";
		if (second != null && second.getImageData() != null) {
			var uris = second.getImageData().getServer().getURIs();
			var file = uris.isEmpty() ? null : GeneralTools.toPath(uris.iterator().next());
			other = file == null ? "" : nameWithoutExtension(file);
		}
		try {
			// Taken before the dialog covers the slide
			var view = qupath.getViewerManager().getRegion().snapshot(null, null);
			var reviews = reviewsFolder();
			var list = issuesList();
			var answer = FlagDialog.ask(qupath.getStage(), slide, other, Flags.types(list), Flags.noted(reviews, slide),
					"Written to " + slide + "/" + Flags.NOTES
							+ (list == null ? ". No list of issues was found: choose one under Settings."
									: " and " + list.getFileName()));
			if (answer == null)
				return;
			byte[] picture = null;
			if (answer.withPicture()) {
				var bytes = new ByteArrayOutputStream();
				ImageIO.write(SwingFXUtils.fromFXImage(view, null), "png", bytes);
				picture = bytes.toByteArray();
			}
			Flags.add(reviews, slide, new Flags.Flag(answer.type(), answer.note(), answer.other(), picture), list,
					LocalDateTime.now());
			Dialogs.showInfoNotification("Tile review", slide + " is flagged: " + answer.type());
			describeSummary();
			if (slideList != null)
				slideList.refresh();
		} catch (IOException e) {
			logger.error("Could not flag {}", slide, e);
			Dialogs.showErrorMessage("Tile review", "The flag could not be saved: " + e.getMessage());
		}
	}

	/** Turn reviews and marks of the old layout into slide folders, in the background. */
	private void convertReviews(Button button) {
		if (job != null) {
			show("Wait until the review being made is done.");
			return;
		}
		var reviews = reviewsFolder();
		// Nothing may be open while its files are moved
		unload();
		show("Making slide folders...");
		button.setDisable(true);
		Thread.ofPlatform().name("tile-review-convert").start(() -> {
			String text;
			try {
				int n = SlideFolder.convert(reviews);
				text = n == 0 ? "All reviews are in slide folders already."
						: String.format("%,d slides are now in slide folders.", n);
			} catch (IOException | RuntimeException e) {
				logger.error("Could not make slide folders in {}", reviews, e);
				text = "Could not make all slide folders: " + e.getMessage();
			}
			var result = text;
			Platform.runLater(() -> {
				button.setDisable(false);
				settingsChanged();
				Dialogs.showInfoNotification("Tile review", result);
			});
		});
	}

	private void settingsChanged() {
		describeSettings();
		todo = null;
		todoTime = null;
		stopJob();
		stopPreparing();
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
		var current = reviewViewer();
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

	/**
	 * Another viewer was chosen, or the image in it changed. Clicking the slide opened to compare, or going back to
	 * the reviewed one, changes nothing.
	 */
	private void viewerChanged() {
		var current = qupath.getViewer();
		if (slides.isActive() || slides.isSecond(current))
			return;
		if (current != null && current == viewer && current.getImageData() != null
				&& current.getImageData() == loadedData && (overlay != null || job != null))
			return;
		load();
	}

	/** The viewer with the slide to review: the chosen one, unless that shows the slide opened to compare. */
	private QuPathViewer reviewViewer() {
		var current = qupath.getViewer();
		if (slides.isSecond(current))
			return slides.first() != null ? slides.first() : viewer;
		return current;
	}

	/** Show the review of the current image. If there is none, or it is out of date, make it. */
	void load() {
		load(automatic.get());
	}

	/** @param make whether to make a review that is missing or out of date; false right after making one */
	private void load(boolean make) {
		unload();
		if (slides.isActive()) {
			show("The tile review is off while two slides are compared. Close the other slide in the Compare slides "
					+ "tab to come back to it.");
			return;
		}
		var slide = currentSlide();
		if (job != null && !jobSlide.equals(slide))
			stopJob();
		if (slide != null) {
			if (slide.getParent() != null)
				slidesFolder.set(slide.getParent().toString());
			if (!slide.equals(todoSlide))
				todoSlide = null;
		}
		readTodo();
		viewer = reviewViewer();
		loadedData = viewer == null ? null : viewer.getImageData();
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
		if (!SlideFolder.hasReview(path)) {
			missing("This slide has no review yet.", make);
			return;
		}
		// Reading the review takes longer than showing the slide, which shouldn't wait for it
		show("");
		int id = ++loading;
		reading = true;
		Thread.ofPlatform().name("tile-review-load").daemon().start(() -> {
			try {
				var review = new SlideReview(path);
				boolean outOfDate = make && isOutOfDate(review);
				Platform.runLater(() -> {
					if (id == loading) {
						reading = false;
						open(review, outOfDate, make, slide, server, path);
					} else
						closeQuietly(review);
				});
			} catch (IOException | RuntimeException e) {
				logger.error("Could not read {}", path, e);
				Platform.runLater(() -> {
					if (id == loading) {
						reading = false;
						show("Could not read " + path + ": " + e.getMessage(), makeNow);
					}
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
					SlideFolder.marks(reviewsFolder(), nameWithoutExtension(slide)), review);
		} catch (IOException e) {
			logger.warn("Corrections are off for {}", slide, e);
			problem = "Corrections are off: " + e.getMessage();
		}
		check.setDisable(corrections == null);
		overlay = new ReviewOverlay(viewer, review, filter);
		overlay.loadingChanged = this::describeLoading;
		overlay.corrections = corrections;
		overlay.mine = mine.get();
		decisions = new Decisions(review);
		decisions.setMine(mine.get());
		filter.decisions = decisions;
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
		thresholds.setVisible(review.tiles.stream().anyMatch(ReviewTile::hasImage));
		cutoff.setVisible(!review.cutoffs.isEmpty());
		cutoffText.setVisible(!review.cutoffs.isEmpty());
		resetThresholds();
		readCorrected();
		describeSummary();
		showTab.run();
		prepareAhead();
		if (slide.equals(todoSlide)) {
			todoSlide = null;
			startTodo();
		}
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
		if (preparer != null && slide.equals(preparer.current())) {
			show("The review of this slide is being prepared, and is shown when it is ready.");
			return;
		}
		// The open slide comes first
		stopPreparing();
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
				error = runner.make(setup, slide, outDir, setup.tag(), text -> Platform.runLater(() -> {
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
					show(StampRunner.explain(setup.stamp(), problem), makeNow);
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
		reading = false;
		window.hide();
		stopChecking();
		corrections = null;
		lastDone = null;
		window.setLast("");
		if (overlay == null)
			return;
		viewer.getCustomOverlayLayers().remove(overlay);
		viewer.getView().removeEventFilter(MouseEvent.ANY, mouse);
		qupath.getStage().removeEventFilter(KeyEvent.ANY, keys);
		hoverCurtain(false);
		overlay.close();
		overlay = null;
		decisions = null;
		window.setTried(null);
		draggingCurtain = false;
		backQuoteDown = false;
	}

	private void fillStatuses(SlideReview review) {
		installing = true;
		filter.statuses.clear();
		statusRows.getChildren().clear();
		statusCounts.clear();
		// Those that other thresholds or marks can give too
		var possible = new LinkedHashSet<>(review.counts.keySet());
		if (review.tiles.stream().anyMatch(ReviewTile::hasImage)) {
			possible.add(Corrections.KEPT);
			possible.add(Corrections.TOO_LITTLE);
			possible.addAll(review.otherwise);
		}
		var names = possible.stream()
				.sorted(Comparator.comparing((String s) -> !s.equals("kept"))
						.thenComparing(s -> s.startsWith("background"))
						.thenComparing(s -> -review.counts.getOrDefault(s, 0)))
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
			var count = new Label();
			statusCounts.put(status, count);
			var row = new HBox(8, color, box, gap, count);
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
				tiles.stream().filter(t -> filter.statuses.contains(decisions.status(t)) && change.in(t)).count())));
		shown.setText(String.format("%,d of %,d tiles shown", tiles.stream().filter(filter::shows).count(), tiles.size()));
		overlay.repaint();
	}

	private void applyView() {
		compareText.setText(switch (compare.get()) {
			case RAW -> "The slide as it is. Press ` to go back to the processed tiles.";
			case PROCESSED -> "Processed tiles over the slide. Press ` to see the raw slide.";
			case SPLIT -> "Raw on the left of the line, processed on the right: drag the line or its handle.";
		});
		if (compare.get() != Compare.SPLIT)
			hoverCurtain(false);
		if (overlay == null)
			return;
		overlay.showProcessed = compare.get() != Compare.RAW;
		overlay.showOutlines = outlines.isSelected();
		overlay.processedOpacity = opacity.getValue();
		overlay.curtain = compare.get() == Compare.SPLIT ? curtainAt : -1;
		overlay.repaint();
		describeLoading();
	}

	/** Switch to the raw slide, or back to what was shown before. */
	private void toggleRaw() {
		compare.set(compare.get() == Compare.RAW ? beforeRaw : Compare.RAW);
	}

	/** How many tile pictures are still being read, with a button to stop or go on. */
	private void describeLoading() {
		if (overlay == null)
			return;
		int left = overlay.pending();
		if (overlay.isStopped()) {
			loadingText.setText("Loading stopped: tiles not loaded yet stay blurry.");
			loadingButton.setText("Load");
			loadingButton.setDisable(false);
		} else {
			loadingText.setText(left > 0 ? String.format("Loading tiles: %,d left", left) : "Tiles loaded.");
			loadingButton.setText("Stop");
			loadingButton.setDisable(left == 0);
		}
	}

	/** Whether a press here would grab the curtain: near the line, or on its handle. */
	private boolean onCurtain(MouseEvent e) {
		if (compare.get() != Compare.SPLIT)
			return false;
		var view = viewer.getView();
		double dx = Math.abs(e.getX() - curtainAt * view.getWidth());
		double dy = Math.abs(e.getY() - view.getHeight() / 2);
		return dx <= CURTAIN_GRAB_PX || (dx <= ReviewOverlay.KNOB_PX + 2 && dy <= ReviewOverlay.KNOB_PX + 2);
	}

	/** Show a cursor that says the curtain can be dragged while the mouse is over it. */
	private void hoverCurtain(boolean over) {
		if (over == overCurtain || viewer == null)
			return;
		overCurtain = over;
		var view = viewer.getView();
		if (over) {
			cursorBeforeCurtain = view.getCursor();
			view.setCursor(Cursor.H_RESIZE);
		} else {
			view.setCursor(cursorBeforeCurtain);
		}
	}

	private void handleKey(KeyEvent e) {
		if (e.getCode() == KeyCode.X && e.getEventType() == KeyEvent.KEY_PRESSED && overlay != null
				&& !(e.getTarget() instanceof TextInputControl)
				&& !e.isShortcutDown() && !e.isAltDown() && !e.isShiftDown()) {
			mine.set(!mine.get());
			e.consume();
			return;
		}
		if (e.getCode() != KeyCode.BACK_QUOTE)
			return;
		if (e.getEventType() == KeyEvent.KEY_PRESSED) {
			// A key held down repeats: switch only once per press
			if (!backQuoteDown && overlay != null && !(e.getTarget() instanceof TextInputControl))
				toggleRaw();
			backQuoteDown = true;
		} else if (e.getEventType() == KeyEvent.KEY_RELEASED) {
			backQuoteDown = false;
		}
	}

	private void handleMouse(MouseEvent e) {
		if (overlay == null)
			return;
		double width = viewer.getView().getWidth();
		var type = e.getEventType();
		if (type == MouseEvent.MOUSE_MOVED) {
			hoverCurtain(onCurtain(e));
		} else if (type == MouseEvent.MOUSE_EXITED) {
			if (!draggingCurtain)
				hoverCurtain(false);
		} else if (type == MouseEvent.MOUSE_PRESSED) {
			draggingCurtain = e.getButton() == MouseButton.PRIMARY && onCurtain(e);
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
		window.show(overlay.review, viewer.getServer(), tile, corrections);
	}

	/** The user is done with the marks of the selected tile: open the next one. */
	private void done() {
		if (overlay == null || overlay.selected == null)
			return;
		lastDone = overlay.selected;
		window.setLast("Last: column " + lastDone.col() + ", row " + lastDone.row() + "  (Backspace to go back)");
		if (!checking.isEmpty())
			nextUnchecked();
		else if (hasNext())
			step(1);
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
		if (checking.isEmpty()) {
			Dialogs.showInfoNotification("Tile review", "No tile of this slide depends on how much tissue it has.");
			return;
		}
		check.setText("Stop checking");
		doingTodo = false;
		describeCorrections();
		nextUnchecked();
	}

	private void stopChecking() {
		if (checking.isEmpty())
			return;
		checking = List.of();
		doingTodo = false;
		describeTodo();
		check.setText("Check random tiles");
		describeCorrections();
	}

	/** The name reviews and corrections of the open slide have. */
	private String slideName() {
		var slide = currentSlide();
		return slide == null ? "" : nameWithoutExtension(slide);
	}

	/** Read the to-do list if there is a new one. */
	private void readTodo() {
		String problem = null;
		var file = reviewsFolder().resolve(TodoList.FILE);
		try {
			var time = Files.exists(file) ? Files.getLastModifiedTime(file) : null;
			if (time == null || !time.equals(todoTime)) {
				todo = null;
				todo = TodoList.read(reviewsFolder());
				todoTime = time;
			}
		} catch (IOException e) {
			logger.warn("Could not read the to-do list", e);
			problem = "The list can't be used: " + e.getMessage();
		}
		describeTodo();
		if (problem != null) {
			todoText.setText(problem);
			todoBox.setVisible(true);
		}
	}

	private void describeTodo() {
		todoBox.setVisible(todo != null);
		if (todo == null) {
			todoButton.setVisible(false);
			return;
		}
		todoText.setText(todo.describe(slideName()));
		todoButton.setText(doingTodo ? "Stop" : "Go through them");
		todoButton.setVisible(doingTodo || todo.nextSlide() != null);
	}

	private void toggleTodo() {
		// The listed tiles are gone through on one slide, so a comparison is closed first. That loads the review again
		if (slides.isActive())
			slides.stop(true);
		if (doingTodo) {
			window.hide();
			stopChecking();
			select(null);
		} else if (overlay != null && corrections != null && todo.left(slideName()) > 0) {
			stopChecking();
			startTodo();
		} else {
			if (todo.left(slideName()) > 0) {
				if (overlay == null && isReviewComing()) {
					// Starts once the review is here. Passing it over now would leave its tiles undone
					todoSlide = currentSlide();
					return;
				}
				// Its review or corrections can't be used, which the tab says
				todo.pass(slideName());
			}
			nextTodoSlide();
		}
	}

	/** Whether the review of the open slide is being read, made or prepared. */
	private boolean isReviewComing() {
		var slide = currentSlide();
		return reading || job != null || preparer != null && slide != null && slide.equals(preparer.current());
	}

	/** Go through the listed tiles of the open slide, and then on to the next one. */
	private void startTodo() {
		if (todo == null)
			return;
		checking = corrections == null ? List.of() : todo.tiles(slideName(), overlay.review);
		doingTodo = !checking.isEmpty();
		describeTodo();
		if (doingTodo) {
			describeCorrections();
			nextUnchecked();
		} else {
			todo.pass(slideName());
			nextTodoSlide();
		}
	}

	private void nextTodoSlide() {
		String name;
		while ((name = todo.nextSlide()) != null) {
			var slide = findSlide(name);
			if (slide != null) {
				todoSlide = slide;
				try {
					if (!qupath.openImage(reviewViewer(), slide.toString()))
						todoSlide = null;
				} catch (IOException e) {
					logger.error("Could not open {}", slide, e);
					todoSlide = null;
				}
				if (todoSlide != null)
					return;
			}
			todo.pass(name);
		}
		describeTodo();
	}

	/** The slide with this name in its own folder or in that of the last one opened, or null. */
	private Path findSlide(String name) {
		var own = SlideList.own(reviewsFolder().resolve(name), name);
		if (own != null)
			return own;
		if (slidesFolder.get().isBlank())
			return null;
		try (var files = Files.newDirectoryStream(Path.of(slidesFolder.get()),
				f -> nameWithoutExtension(f).equals(name) && Files.isRegularFile(f))) {
			var found = files.iterator();
			return found.hasNext() ? found.next() : null;
		} catch (IOException e) {
			logger.warn("Could not look for {}", name, e);
			return null;
		}
	}

	private void nextUnchecked() {
		var tile = checking.stream().filter(t -> !corrections.hasMask(t)).findFirst().orElse(null);
		if (tile == null && doingTodo) {
			// What is still open here can't be done, such as tiles without an image
			todo.pass(slideName());
			window.hide();
			stopChecking();
			select(null);
			nextTodoSlide();
		} else if (tile == null) {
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
		var text = String.format("%,d tiles checked on this slide.", corrections.count());
		if (!checking.isEmpty()) {
			long done = checking.stream().filter(corrections::hasMask).count();
			text = String.format("%s: %d of %d done. Press Enter if the rules are right, or mark it yourself.",
					doingTodo ? "Listed tiles of this slide" : "Random check", done, checking.size());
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
