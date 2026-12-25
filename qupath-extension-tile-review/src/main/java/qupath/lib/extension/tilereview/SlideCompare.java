package qupath.lib.extension.tilereview;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.LongConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.value.ChangeListener;
import javafx.collections.ListChangeListener;
import javafx.event.EventHandler;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.VPos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.DragEvent;
import javafx.scene.input.Dragboard;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.text.TextAlignment;
import javafx.util.Duration;
import qupath.fx.dialogs.Dialogs;
import qupath.fx.dialogs.FileChoosers;
import qupath.lib.common.GeneralTools;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.viewer.QuPathViewer;
import qupath.lib.gui.viewer.QuPathViewerListener;
import qupath.lib.gui.viewer.overlays.AbstractOverlay;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObject;
import qupath.lib.regions.ImageRegion;

/**
 * Two slides side by side: the second opens next to the first, is lined up with it, and moves with it, so both
 * show the same place of the tissue. A summary says how alike they are, and what that most likely means.
 * <p>
 * A slide dragged onto the right half of a viewer is compared with the one in it; onto the left half, it replaces it
 * as usual. While comparing, a slide dragged onto either viewer replaces that slide, and the two are lined up again.
 */
class SlideCompare {

	private static final Logger logger = LoggerFactory.getLogger(SlideCompare.class);

	/** Dropped files with these extensions are left to QuPath: they aren't slides. */
	private static final Set<String> NOT_SLIDES = Set.of("qpproj", "qpdata", "groovy", "json", "geojson", "txt",
			"csv", "tsv", "js", "py", "java", "md", "ijm", "yaml", "yml", "xml", "zip", "jar");

	private final QuPathGUI qupath;

	private final VBox content = new VBox(8);
	private final ScrollPane root = new ScrollPane(new SelectableText(content));
	private final Label status = wrapped("");
	private final ProgressBar bar = new ProgressBar(ProgressBar.INDETERMINATE_PROGRESS);
	private final Button cancel = new Button("Cancel");
	private final HBox busyRow = new HBox(8, bar, cancel);
	private final Button choose = new Button("Compare with another slide...");
	private final ToggleButton link = new ToggleButton("Linked");
	private final Button again = new Button("Line up again");
	private final Button check = new Button("Same section here?");
	private final Label checkText = wrapped("");
	private final Button close = new Button("Close the other slide");
	private final Label here = wrapped("");
	private final VBox comparing = new VBox(8);

	private final Label score = new Label();
	private final Label verdict = wrapped("");
	private final GridPane rows = new GridPane();
	private final GridPane scan = new GridPane();
	private final Label scanNote = wrapped("");
	private final VBox summary = new VBox(8);
	private final Button copy = new Button("Copy details");
	/** The summary shown, as text; null if none. */
	private String summaryText;

	/** True from opening the second slide until it is closed. */
	private final BooleanProperty active = new SimpleBooleanProperty(false);

	/** How the two slides are placed on the screen. */
	enum Layout {
		AUTO("Auto", "Side by side or one above the other, whichever shows the slides larger"),
		SIDE("Side by side", "The second slide to the right of the first"),
		STACKED("Top and bottom", "The second slide below the first");

		final String label, tip;

		Layout(String label, String tip) {
			this.label = label;
			this.tip = tip;
		}
	}

	private final ObjectProperty<Layout> layout = new SimpleObjectProperty<>(Layout.AUTO);
	private final Label layoutText = small("");

	/**
	 * Below this downsample, the exact place of the cells is looked for at full resolution: the pieces are fitted at
	 * {@link SlideAlignment} 4 µm per pixel, which leaves them a few full-resolution pixels off.
	 */
	private static final double EXACT_DS = 16;
	/** The exact place is measured at the middle of squares of this side (full-resolution pixels of the first slide). */
	static final int CELL = 256;
	/** Measured, but the exact place couldn't be told there. */
	static final Point2D NONE = new Point2D.Double(Double.NaN, Double.NaN);
	/** Exact places (see {@link SlideAlignment#exact}) by square, for the current alignment. */
	private final Map<Long, Point2D> exact = new HashMap<>();
	/** Squares to measure, the most wanted first. */
	private final Deque<Long> wanted = new ArrayDeque<>();
	private boolean measuring;
	/** What the first viewer showed when this last fitted the slides; null if never. */
	private View fittedAt;
	/** Set while the slides are being lined up automatically. */
	private boolean aligning;
	/** The viewer the user moved last, which the other follows. */
	private QuPathViewer leader;
	/** Where the mouse is, in that viewer's pixels, for the cross in the other; null if not in either. */
	private QuPathViewer mouseIn;
	private Point2D mouseAt;
	/** Whether the slides were one above the other before this placed them; null if this hasn't moved them. */
	private Boolean stackedBefore;

	private QuPathViewer first;
	private QuPathViewer second;
	/** Null until the slides are lined up. */
	private SlideAlignment alignment;
	/** Whether this added the column the second slide is in, and so removes it again. */
	private boolean addedColumn;
	/** QuPath's own way of moving viewers together, which is off while these are linked. */
	private boolean qupathSync;
	/** Increased whenever work in the background is no longer wanted. */
	private int generation;
	private volatile boolean cancelled;
	/** Where each viewer was put to follow the other: when it reports that place, it is not the user moving it. */
	private final Map<QuPathViewer, double[]> placed = new HashMap<>();
	private final Map<QuPathViewer, Mark> marks = new HashMap<>();
	/** The slide's name, at the top of each viewer. */
	private final Map<QuPathViewer, Label> nameTags = new HashMap<>();
	private boolean installed;
	/** Set while this turns the link on or off, so that it isn't taken as the user lining up by hand. */
	private boolean quiet;

	/** Viewers that take dropped slides. */
	private final Set<Node> dropTargets = Collections.newSetFromMap(new WeakHashMap<>());
	private Region dropHint;
	/** Set once a slide is dropped, until the next drag comes into a viewer. */
	private boolean justDropped;
	/** Brings the tab with this to the front. */
	private Runnable showTab = () -> {};

	private final QuPathViewerListener listener = new QuPathViewerListener() {
		@Override
		public void imageDataChanged(QuPathViewer viewer, ImageData<BufferedImage> before, ImageData<BufferedImage> after) {
			Platform.runLater(() -> {
				if (!installed)
					return;
				if (after == null)
					stop(false);
				else
					align();
			});
		}

		@Override
		public void visibleRegionChanged(QuPathViewer viewer, Shape shape) {
			moved(viewer);
		}

		@Override
		public void selectedObjectChanged(QuPathViewer viewer, PathObject pathObjectSelected) {}

		@Override
		public void viewerClosed(QuPathViewer viewer) {
			Platform.runLater(() -> stop(false));
		}
	};
	private final EventHandler<MouseEvent> mouse = this::mouseMoved;
	private final EventHandler<DragEvent> drag = this::dragged;
	/** Colour slides being compared are taken to be H&E, so QuPath doesn't ask. */
	private final ChangeListener<ImageData<BufferedImage>> setType = (v, o, n) -> {
		if (n != null && n.getImageType() == ImageData.ImageType.UNSET && n.getServer().isRGB()) {
			n.setImageType(ImageData.ImageType.BRIGHTFIELD_H_E);
			n.setChanged(false);
		}
	};

	SlideCompare(QuPathGUI qupath) {
		this.qupath = qupath;
		choose.setOnAction(e -> chooseSlide());
		cancel.setOnAction(e -> {
			generation++;
			cancelled = true;
			busy(false, "");
			if (alignment == null)
				status.setText("Cancelled. Line the slides up by hand, then turn on Linked.");
		});
		link.setTooltip(new Tooltip("Moving or zooming one slide moves the other to the same place of the tissue."));
		link.selectedProperty().addListener((v, o, n) -> linkChanged(n));
		again.setOnAction(e -> align());
		check.setOnAction(e -> checkHere());
		close.setOnAction(e -> stop(true));
		bar.setMaxWidth(Double.MAX_VALUE);
		HBox.setHgrow(bar, Priority.ALWAYS);

		score.setStyle("-fx-font-size: 2.6em; -fx-font-weight: bold;");
		// Always whole: the verdict beside it wraps instead
		score.setMinWidth(Region.USE_PREF_SIZE);
		verdict.setStyle("-fx-font-weight: bold;");
		var scoreRow = new HBox(10, score, verdict);
		scoreRow.setAlignment(Pos.CENTER_LEFT);
		HBox.setHgrow(verdict, Priority.ALWAYS);
		for (var grid : List.of(rows, scan)) {
			grid.setHgap(10);
			grid.setVgap(6);
		}
		var nameColumn = new ColumnConstraints();
		nameColumn.setMinWidth(Region.USE_PREF_SIZE);
		var valueColumn = new ColumnConstraints();
		valueColumn.setHgrow(Priority.ALWAYS);
		valueColumn.setFillWidth(true);
		rows.getColumnConstraints().setAll(nameColumn, valueColumn);
		var scanHeading = new Label("Scan details");
		scanHeading.setStyle("-fx-font-weight: bold;");
		copy.setOnAction(e -> copySummary());
		copy.setTooltip(new Tooltip("Copy the score, what it means and the details below as text"));
		var spacer = new Region();
		HBox.setHgrow(spacer, Priority.ALWAYS);
		var summaryHeading = new HBox(8, heading("How alike"), spacer, copy);
		summaryHeading.setAlignment(Pos.CENTER_LEFT);
		summary.getChildren().setAll(summaryHeading, scoreRow, rows, scanHeading, scan, scanNote);

		var layoutLabel = new Label("Layout");
		var layoutRow = new HBox(8, layoutLabel, layoutToggle());
		layoutRow.setAlignment(Pos.CENTER_LEFT);
		layout.addListener((v, o, n) -> arrange());

		comparing.getChildren().setAll(status, busyRow, summary,
				new Separator(), layoutRow, layoutText, new HBox(8, link, again),
				small("Turn off Linked to move one slide alone, to line them up better by hand; turning it on again "
						+ "keeps them as they are then. A yellow cross shows where the mouse is, on the other slide."),
				here,
				new Separator(), check, checkText, new Separator(), close);
		for (var node : List.<Node>of(status, busyRow, here, checkText, comparing, summary, scanNote, layoutText))
			node.managedProperty().bind(node.visibleProperty());
		comparing.setVisible(false);
		summary.setVisible(false);
		busy(false, "");

		content.getChildren().setAll(heading("Compare two slides"),
				wrapped("Drag a slide onto the right half of the viewer to compare it with the slide there (onto the "
						+ "left half replaces it, as usual), or:"),
				choose, comparing);
		content.setPadding(new Insets(10));
		root.setFitToWidth(true);

		// Every viewer takes dropped slides, also those added later
		var viewers = qupath.getViewerManager().getAllViewers();
		viewers.forEach(this::takeDrops);
		viewers.addListener((ListChangeListener<QuPathViewer>)c -> c.getList().forEach(this::takeDrops));
	}

	Node getNode() {
		return root;
	}

	/** Buttons to choose the layout. */
	private Node layoutToggle() {
		var group = new ToggleGroup();
		var row = new HBox();
		for (var choice : Layout.values()) {
			var button = new ToggleButton(choice.label);
			button.setTooltip(new Tooltip(choice.tip));
			button.setUserData(choice);
			button.setToggleGroup(group);
			button.setFocusTraversable(false);
			button.setSelected(choice == layout.get());
			row.getChildren().add(button);
		}
		group.selectedToggleProperty().addListener((v, o, n) -> {
			if (n == null)
				o.setSelected(true);
			else
				layout.set((Layout)n.getUserData());
		});
		return row;
	}

	void setShowTab(Runnable showTab) {
		this.showTab = showTab;
	}

	/** True while two slides are compared. */
	ReadOnlyBooleanProperty activeProperty() {
		return active;
	}

	boolean isActive() {
		return active.get();
	}

	/** Whether this viewer shows the slide opened to compare. */
	boolean isSecond(QuPathViewer viewer) {
		return viewer != null && viewer == second;
	}

	/** The viewer with the slide the other is compared with, or null. */
	/** The viewer with the slide opened to compare, or null. */
	QuPathViewer second() {
		return second;
	}

	QuPathViewer first() {
		return first;
	}

	private static Label wrapped(String text) {
		var label = new Label(text);
		label.setWrapText(true);
		return label;
	}

	private static Label small(String text) {
		var label = wrapped(text);
		label.setStyle("-fx-font-size: 0.9em; -fx-opacity: 0.75;");
		return label;
	}

	private static Label heading(String text) {
		var label = new Label(text);
		label.setStyle("-fx-font-weight: bold;");
		return label;
	}

	/** Show or hide the progress row, with a text that says what is being done. */
	private void busy(boolean on, String text) {
		busyRow.setVisible(on);
		again.setDisable(on);
		check.setDisable(on || alignment == null);
		if (on || !text.isEmpty())
			status.setText(text);
		status.setVisible(!status.getText().isEmpty());
	}

	private void setStatus(String text) {
		status.setText(text);
		status.setVisible(!text.isEmpty());
	}

	private void chooseSlide() {
		var viewer = second != null && qupath.getViewer() == second ? first : qupath.getViewer();
		if (viewer == null || viewer.getServer() == null) {
			Dialogs.showInfoNotification("Compare slides", "Open a slide first.");
			return;
		}
		File folder = null;
		var uris = viewer.getServer().getURIs();
		if (!uris.isEmpty()) {
			var path = GeneralTools.toPath(uris.iterator().next());
			if (path != null && path.getParent() != null)
				folder = path.getParent().toFile();
		}
		var file = FileChoosers.buildFileChooser().initialDirectory(folder).title("Slide to compare with").build()
				.showOpenDialog(qupath.getStage());
		if (file != null)
			start(viewer, file.toPath());
	}

	/** Open the slide next to the one in the viewer, and line them up. */
	void start(QuPathViewer viewer, Path slide) {
		stop(true);
		var manager = qupath.getViewerManager();
		var other = manager.getAllViewers().stream().filter(v -> v != viewer && !v.hasServer()).findFirst().orElse(null);
		boolean added = false;
		if (other == null && manager.getAllViewers().size() == 1) {
			manager.addColumn(viewer);
			other = manager.getAllViewers().stream().filter(v -> v != viewer && !v.hasServer()).findFirst().orElse(null);
			added = other != null;
		}
		if (other == null) {
			Dialogs.showErrorMessage("Compare slides",
					"Every viewer shows a slide. Close one of them (or use one viewer only), then try again.");
			return;
		}
		first = viewer;
		second = other;
		addedColumn = added;
		// The tile review steps aside before the second slide opens
		active.set(true);
		first.imageDataProperty().addListener(setType);
		second.imageDataProperty().addListener(setType);
		try {
			if (!qupath.openImage(second, slide.toString(), false, false) || !second.hasServer()) {
				stop(true);
				return;
			}
		} catch (IOException e) {
			logger.error("Could not open {}", slide, e);
			Dialogs.showErrorMessage("Compare slides", "Could not open " + slide.getFileName() + ": " + e.getMessage());
			stop(true);
			return;
		}
		manager.setActiveViewer(first);
		install();
		comparing.setVisible(true);
		showTab.run();
		// The first slide now has half the space it had
		fitBoth();
		align();
	}

	private void install() {
		if (installed)
			return;
		installed = true;
		var manager = qupath.getViewerManager();
		qupathSync = manager.getSynchronizeViewers();
		manager.setSynchronizeViewers(false);
		for (var viewer : List.of(first, second)) {
			viewer.addViewerListener(listener);
			viewer.getView().addEventFilter(MouseEvent.ANY, mouse);
			var mark = new Mark(viewer);
			marks.put(viewer, mark);
			viewer.getCustomOverlayLayers().add(mark);
			var tag = nameTag();
			nameTags.put(viewer, tag);
			viewer.getView().getChildren().add(tag);
		}
		showNames();
	}

	/** A label for a slide's name, at the top of a viewer, that the mouse goes through. */
	private static Label nameTag() {
		var tag = new Label();
		tag.setMouseTransparent(true);
		tag.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
		tag.setStyle("-fx-background-color: rgba(0, 0, 0, 0.6); -fx-text-fill: white; -fx-font-weight: bold; "
				+ "-fx-padding: 3 10 3 10; -fx-background-radius: 4;");
		StackPane.setAlignment(tag, Pos.TOP_CENTER);
		StackPane.setMargin(tag, new Insets(6));
		return tag;
	}

	/** Each viewer's slide name, at its top. */
	private void showNames() {
		nameTags.forEach((viewer, tag) -> {
			tag.setText(viewer.hasServer() ? SlideSummary.name(viewer.getServer()) : "");
			tag.setVisible(!tag.getText().isEmpty());
		});
	}

	/**
	 * Stop comparing.
	 * @param closeSecond also close the second slide, and the column this added for it
	 */
	void stop(boolean closeSecond) {
		generation++;
		cancelled = true;
		if (installed) {
			installed = false;
			for (var viewer : List.of(first, second)) {
				viewer.removeViewerListener(listener);
				viewer.getView().removeEventFilter(MouseEvent.ANY, mouse);
				var mark = marks.remove(viewer);
				if (mark != null)
					viewer.getCustomOverlayLayers().remove(mark);
				var tag = nameTags.remove(viewer);
				if (tag != null)
					viewer.getView().getChildren().remove(tag);
				viewer.repaint();
			}
			qupath.getViewerManager().setSynchronizeViewers(qupathSync);
		}
		// The viewers go back to how they were placed (a viewer this added goes away below)
		if (stackedBefore != null && !addedColumn && first != null && second != null)
			place(stackedBefore);
		stackedBefore = null;
		var viewer = second;
		second = null;
		aligning = false;
		fittedAt = null;
		setAlignment(null);
		leader = null;
		mouseIn = null;
		placed.clear();
		setLinked(false);
		if (first != null)
			first.imageDataProperty().removeListener(setType);
		if (viewer != null) {
			viewer.imageDataProperty().removeListener(setType);
			if (closeSecond) {
				viewer.resetImageData();
				if (addedColumn) {
					var manager = qupath.getViewerManager();
					if (first != null)
						manager.setActiveViewer(first);
					manager.setGridSize(1, 1);
					// The first slide has the whole space again: shown whole, not wherever the old view lands
					layOut();
					if (first != null && first.hasServer())
						first.zoomToFit();
				}
			}
		}
		addedColumn = false;
		first = null;
		comparing.setVisible(false);
		summary.setVisible(false);
		checkText.setVisible(false);
		here.setVisible(false);
		setStatus("");
		busy(false, "");
		active.set(false);
	}

	/** Line the slides up automatically, then work out how alike they are, in the background. */
	private void align() {
		if (first == null || second == null || !first.hasServer() || !second.hasServer())
			return;
		showNames();
		int id = ++generation;
		cancelled = false;
		setAlignment(null);
		setLinked(false);
		checkText.setVisible(false);
		summary.setVisible(false);
		busy(true, "Lining up the slides");
		// By the slides' shapes now; by the tissue they share once lined up
		aligning = true;
		arrange();
		var a = first.getServer();
		var b = second.getServer();
		Thread.ofPlatform().name("tile-review-align").daemon().start(() -> {
			SlideAlignment found = null;
			String problem = null;
			try {
				found = SlideAlignment.find(a, b, () -> cancelled || id != generation, text -> progress(id, text));
			} catch (InterruptedIOException e) {
				return;
			} catch (IOException | RuntimeException e) {
				logger.warn("Could not line up the slides", e);
				problem = e.getMessage();
			}
			var result = found;
			var error = problem;
			Platform.runLater(() -> {
				if (id != generation)
					return;
				if (result == null) {
					setStatus("Could not line up the slides: " + error
							+ "\nMove the second slide by hand to the same place, then turn on Linked.");
					aligning = false;
					arrange();
					return;
				}
				// Linked straight away: the slides can be looked at while the rest is worked out
				setAlignment(result);
				setStatus("");
				placed.clear();
				aligning = false;
				boolean untouched = fittedAt != null && fittedAt.equals(view(first));
				arrange();
				setLinked(true);
				leader = first;
				// Both slides whole, now that it is known where one lies on the other, unless the user has moved
				if (untouched)
					fitBoth();
				else
					follow(first, second);
				check.setDisable(false);
			});
			summarize(id, a, b, result, error);
		});
	}

	/** Work out the summary (on this thread) and show it. */
	private void summarize(int id, qupath.lib.images.servers.ImageServer<BufferedImage> a,
			qupath.lib.images.servers.ImageServer<BufferedImage> b, SlideAlignment found, String failure) {
		try {
			var result = SlideSummary.compute(a, b, found, failure, () -> cancelled || id != generation,
					text -> progress(id, text));
			Platform.runLater(() -> {
				if (id != generation)
					return;
				busy(false, "");
				showSummary(result);
			});
		} catch (InterruptedIOException e) {
			// No longer wanted
		} catch (RuntimeException e) {
			logger.warn("Could not compare the slides", e);
			Platform.runLater(() -> {
				if (id == generation)
					busy(false, "Could not compare the slides: " + e.getMessage());
			});
		}
	}

	/** Summarize again, in the background, e.g. after lining up by hand. */
	private void summarizeAgain() {
		if (alignment == null || first == null || second == null)
			return;
		int id = ++generation;
		cancelled = false;
		busy(true, "Comparing the slides");
		var a = first.getServer();
		var b = second.getServer();
		var found = alignment;
		Thread.ofPlatform().name("tile-review-summary").daemon().start(() -> summarize(id, a, b, found, null));
	}

	private void progress(int id, String text) {
		Platform.runLater(() -> {
			if (id == generation && busyRow.isVisible())
				setStatus(text);
		});
	}

	/** Put the summary on the clipboard, with what "Same section here?" found if it was asked. */
	private void copySummary() {
		if (summaryText == null)
			return;
		var text = summaryText;
		if (checkText.isVisible() && !checkText.getText().isEmpty())
			text += "\nSame section here? (" + String.format("%.0f, %.0f", first.getCenterPixelX(), first.getCenterPixelY())
					+ " on " + SlideSummary.name(first.getServer()) + ")\n" + checkText.getText() + "\n";
		var content = new ClipboardContent();
		content.putString(text);
		Clipboard.getSystemClipboard().setContent(content);
		copy.setText("Copied");
		var back = new PauseTransition(Duration.seconds(1.5));
		back.setOnFinished(e -> copy.setText("Copy details"));
		back.play();
	}

	private void showSummary(SlideSummary result) {
		summaryText = result.asText(SlideSummary.name(first.getServer()), SlideSummary.name(second.getServer()));
		score.setText(Double.isNaN(result.score) ? "—" : String.format("%.0f", result.score));
		score.setTooltip(new Tooltip("Out of 100: the outline (20), the glands (30) and the cells (40) once lined up, "
				+ "and the stain colour (10)."));
		verdict.setText(result.verdict);
		rows.getChildren().clear();
		int r = 0;
		for (var row : result.rows) {
			var name = heading(row.name());
			var value = wrapped(row.value());
			var detail = small(row.detail());
			var cell = new VBox(2, value, detail);
			detail.setVisible(!row.detail().isEmpty());
			detail.managedProperty().bind(detail.visibleProperty());
			GridPane.setValignment(name, VPos.TOP);
			rows.add(name, 0, r);
			rows.add(cell, 1, r++);
		}
		scan.getChildren().clear();
		scan.add(new Label(""), 0, 0);
		scan.add(heading(SlideSummary.name(first.getServer())), 1, 0);
		scan.add(heading(SlideSummary.name(second.getServer())), 2, 0);
		r = 1;
		for (var line : result.scan) {
			scan.add(small(line[0]), 0, r);
			scan.add(new Label(line[1]), 1, r);
			scan.add(new Label(line[2]), 2, r++);
		}
		scanNote.setText(result.scanNote);
		scanNote.setVisible(!result.scanNote.isEmpty());
		summary.setVisible(true);
	}

	/** Let a viewer take dropped slides. */
	private void takeDrops(QuPathViewer viewer) {
		var view = viewer.getView();
		if (dropTargets.add(view)) {
			view.addEventFilter(DragEvent.ANY, drag);
			// The mouse moves only once no slide is dragged: whatever drop hint is left is out of date
			view.addEventFilter(MouseEvent.MOUSE_MOVED, e -> hideDropHint());
		}
	}

	/** What a slide dropped on a viewer does. */
	private enum Drop {
		/** Left to QuPath: open it in place of the slide there. */
		REPLACE,
		/** Compare it with the slide there. */
		COMPARE,
		/** While comparing: put it in place of the first slide, and line up again. */
		FIRST,
		/** While comparing: put it in place of the second slide, and line up again. */
		SECOND
	}

	private QuPathViewer viewerOf(Object view) {
		return qupath.getViewerManager().getAllViewers().stream().filter(v -> v.getView() == view)
				.findFirst().orElse(null);
	}

	/** The one slide being dragged, or null if it is something else. */
	private static Path slideIn(Dragboard board) {
		if (!board.hasFiles() || board.getFiles().size() != 1)
			return null;
		var file = board.getFiles().getFirst();
		var name = file.getName().toLowerCase();
		int dot = name.lastIndexOf('.');
		if (file.isDirectory() && !name.endsWith(".zarr"))
			return null;
		if (dot >= 0 && NOT_SLIDES.contains(name.substring(dot + 1)))
			return null;
		return file.toPath();
	}

	private Drop dropFor(QuPathViewer viewer, double x) {
		if (viewer == null)
			return null;
		if (installed)
			return viewer == first ? Drop.FIRST : viewer == second ? Drop.SECOND : null;
		if (!viewer.hasServer())
			return null;
		return x >= viewer.getView().getWidth() / 2 ? Drop.COMPARE : Drop.REPLACE;
	}

	private void dragged(DragEvent e) {
		var view = e.getSource();
		var type = e.getEventType();
		if (type == DragEvent.DRAG_ENTERED || type == DragEvent.DRAG_ENTERED_TARGET) {
			justDropped = false;
			return;
		}
		if (type == DragEvent.DRAG_EXITED) {
			hideDropHint();
			return;
		}
		// What comes after a drop, before another drag comes in, is left over from that drop (on Linux at least)
		if (justDropped || (type != DragEvent.DRAG_OVER && type != DragEvent.DRAG_DROPPED))
			return;
		var viewer = viewerOf(view);
		var slide = slideIn(e.getDragboard());
		var drop = slide == null ? null : dropFor(viewer, e.getX());
		if (drop == null) {
			hideDropHint();
			return;
		}
		if (type == DragEvent.DRAG_OVER) {
			showDropHint(viewer, drop, slide);
			if (drop != Drop.REPLACE) {
				e.acceptTransferModes(TransferMode.COPY);
				e.consume();
			}
			return;
		}
		hideDropHint();
		justDropped = true;
		if (drop == Drop.REPLACE)
			return;
		e.setDropCompleted(true);
		e.consume();
		Platform.runLater(() -> dropped(viewer, drop, slide));
	}

	private void dropped(QuPathViewer viewer, Drop drop, Path slide) {
		hideDropHint();
		if (drop == Drop.COMPARE) {
			start(viewer, slide);
			return;
		}
		// Its listener lines the slides up again
		try {
			if (!qupath.openImage(viewer, slide.toString(), false, false))
				logger.info("{} was not opened", slide);
		} catch (IOException e) {
			logger.error("Could not open {}", slide, e);
			Dialogs.showErrorMessage("Compare slides", "Could not open " + slide.getFileName() + ": " + e.getMessage());
		}
	}

	/** Show what dropping here would do: two halves, the one under the mouse lit. */
	private void showDropHint(QuPathViewer viewer, Drop drop, Path slide) {
		var view = viewer.getView();
		String here = viewer.hasServer() ? SlideSummary.name(viewer.getServer()) : "";
		String dragged = GeneralTools.stripExtension(slide.getFileName().toString());
		// Already shown: drag events come many times a second
		if (dropHint != null && dropHint.getParent() == view && (drop + dragged).equals(dropHint.getUserData()))
			return;
		Region hint;
		if (drop == Drop.REPLACE || drop == Drop.COMPARE) {
			var left = hintLabel("Open " + dragged + "\n(instead of " + here + ")", drop == Drop.REPLACE);
			var right = hintLabel("Compare " + dragged + "\nwith " + here, drop == Drop.COMPARE);
			HBox.setHgrow(left, Priority.ALWAYS);
			HBox.setHgrow(right, Priority.ALWAYS);
			var both = new HBox(left, right);
			left.prefWidthProperty().bind(both.widthProperty().divide(2));
			right.prefWidthProperty().bind(both.widthProperty().divide(2));
			hint = both;
		} else {
			hint = hintLabel(drop == Drop.FIRST ? "Compare " + dragged + " instead of " + here
					: "Compare with " + dragged + " instead of " + here, true);
		}
		hideDropHint();
		hint.setUserData(drop + dragged);
		hint.setMouseTransparent(true);
		hint.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
		view.getChildren().add(hint);
		dropHint = hint;
	}

	private static Label hintLabel(String text, boolean lit) {
		var label = new Label(text);
		label.setWrapText(true);
		label.setTextAlignment(TextAlignment.CENTER);
		label.setAlignment(Pos.CENTER);
		label.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
		label.setStyle(lit
				? "-fx-background-color: rgba(30, 110, 220, 0.45); -fx-text-fill: white; -fx-font-size: 1.5em; "
						+ "-fx-font-weight: bold; -fx-border-color: white; -fx-border-width: 3; -fx-border-style: dashed;"
				: "-fx-background-color: rgba(0, 0, 0, 0.3); -fx-text-fill: rgba(255, 255, 255, 0.75); "
						+ "-fx-font-size: 1.2em;");
		return label;
	}

	private void hideDropHint() {
		if (dropHint != null && dropHint.getParent() instanceof Pane pane)
			pane.getChildren().remove(dropHint);
		dropHint = null;
	}

	private void setLinked(boolean on) {
		quiet = true;
		link.setSelected(on);
		quiet = false;
	}

	/**
	 * Turned on by the user: link the slides as they are shown now. If either was moved while they weren't linked,
	 * the user lined them up by hand: what is in the middle of both is then the same place.
	 */
	private void linkChanged(boolean on) {
		if (quiet || !on || first == null || second == null || !installed)
			return;
		if (alignment == null || !shownTogether()) {
			// Lined up by hand: what is in the middle of both is the same place
			var byHand = byHand();
			setAlignment(alignment == null ? SlideAlignment.manual(byHand)
					: alignment.replace(alignment.pieceOnFirst(first.getCenterPixelX(), first.getCenterPixelY()), byHand));
			setStatus("");
			placed.clear();
			leader = first;
			follow(first, second);
			summarizeAgain();
			return;
		}
		placed.clear();
		leader = first;
		follow(first, second);
	}

	/** Whether the second slide is shown where linking would put it. */
	private boolean shownTogether() {
		double x = first.getCenterPixelX(), y = first.getCenterPixelY();
		var t = firstToSecond(x, y, false);
		var at = t.transform(new Point2D.Double(x, y), null);
		// Kept on the slide when following, as there
		var server = second.getServer();
		at.setLocation(Math.clamp(at.getX(), 0, server.getWidth()), Math.clamp(at.getY(), 0, server.getHeight()));
		double ds = first.getDownsampleFactor() * Math.sqrt(Math.abs(t.getDeterminant()));
		// Two pixels on the screen, and as good as the same zoom and rotation
		return at.distance(second.getCenterPixelX(), second.getCenterPixelY()) <= 2 * ds
				&& Math.abs(second.getDownsampleFactor() / ds - 1) < 1e-3
				&& Math.abs(Math.sin(second.getRotation() - rotationFor(first.getRotation(), t))) < 1e-3;
	}

	/** The rotation of a viewer following the leader, with the transform from the leader's pixels to its own. */
	private static double rotationFor(double leader, AffineTransform t) {
		// Mirrored can't be shown: then it isn't turned at all
		double turn = t.getDeterminant() < 0 ? 0 : Math.atan2(t.getShearY(), t.getScaleX());
		double rotation = leader - turn;
		return ((rotation % (2 * Math.PI)) + 2 * Math.PI) % (2 * Math.PI);
	}

	/** From the second slide to the first, as the two are shown now. */
	private AffineTransform byHand() {
		return byHand(view(first), view(second));
	}

	/**
	 * What a viewer shows: its centre (full-resolution pixels), downsample and rotation (radians). The viewer draws
	 * a pixel p at R(rotation) (p - centre) / downsample from the middle of the screen.
	 */
	record View(double x, double y, double downsample, double rotation) {}

	private static View view(QuPathViewer viewer) {
		return new View(viewer.getCenterPixelX(), viewer.getCenterPixelY(), viewer.getDownsampleFactor(),
				viewer.getRotation());
	}

	/** From the second view's pixels to the first's, if both show the same place at the same place on the screen. */
	static AffineTransform byHand(View first, View second) {
		// R(r1) (p1 - c1) / ds1 = R(r2) (p2 - c2) / ds2, so p1 = c1 + ds1 / ds2 R(r2 - r1) (p2 - c2)
		var t = AffineTransform.getTranslateInstance(first.x(), first.y());
		t.rotate(second.rotation() - first.rotation());
		t.scale(first.downsample() / second.downsample(), first.downsample() / second.downsample());
		t.translate(-second.x(), -second.y());
		return t;
	}

	/**
	 * Where a viewer should be to show what the leader shows, at the same place on the screen.
	 * @param toFollower from the leader's pixels to the follower's
	 */
	static View follow(View leader, AffineTransform toFollower) {
		var at = toFollower.transform(new Point2D.Double(leader.x(), leader.y()), null);
		double scale = Math.sqrt(Math.abs(toFollower.getDeterminant()));
		return new View(at.getX(), at.getY(), leader.downsample() * scale, rotationFor(leader.rotation(), toFollower));
	}

	/** One of the viewers moved: move the other to the same place, unless this is where it was put to follow. */
	private void moved(QuPathViewer viewer) {
		if (!installed || alignment == null)
			return;
		if (placedMatches(viewer))
			return;
		placed.remove(viewer);
		var other = viewer == first ? second : first;
		describeHere();
		leader = viewer;
		if (link.isSelected())
			follow(viewer, other);
	}

	/** Whether the viewer is still where it was put to follow the other. */
	private boolean placedMatches(QuPathViewer viewer) {
		var at = placed.get(viewer);
		if (at == null)
			return false;
		double tolerance = 1e-6 * viewer.getDownsampleFactor();
		return Math.abs(at[0] - viewer.getDownsampleFactor()) <= 1e-9 * at[0]
				&& Math.abs(at[1] - viewer.getCenterPixelX()) <= tolerance
				&& Math.abs(at[2] - viewer.getCenterPixelY()) <= tolerance
				&& Math.abs(at[3] - viewer.getRotation()) <= 1e-9;
	}

	/** Put the follower where the leader is, at the same size on the screen and turned the same way. */
	private void follow(QuPathViewer leader, QuPathViewer follower) {
		if (alignment == null || !leader.hasServer() || !follower.hasServer())
			return;
		double x = leader.getCenterPixelX(), y = leader.getCenterPixelY();
		// From the leader's pixels to the follower's, at the exact place when zoomed in
		boolean near = leader.getDownsampleFactor() <= EXACT_DS;
		var t = leader == first ? firstToSecond(x, y, near) : secondToFirst(x, y, near);
		var to = follow(view(leader), t);
		// Where the other slide has nothing that matches, as near as its edge: never off in the dark
		var server = follower.getServer();
		follower.setRotation(to.rotation());
		follower.setDownsampleFactor(to.downsample());
		follower.setCenterPixelLocation(Math.clamp(to.x(), 0, server.getWidth()), Math.clamp(to.y(), 0, server.getHeight()));
		placed.put(follower, new double[] {follower.getDownsampleFactor(), follower.getCenterPixelX(),
				follower.getCenterPixelY(), follower.getRotation()});
		describeHere();
	}

	/** Say when the middle of the first slide is away from any tissue found on both. */
	private void describeHere() {
		boolean away = alignment != null && first != null && first.hasServer()
				&& !alignment.onBoth(first.getCenterPixelX(), first.getCenterPixelY());
		here.setText(away ? "The middle of " + SlideSummary.name(first.getServer()) + " is outside the tissue the two share: the other slide "
				+ "shows the nearest piece." : "");
		here.setVisible(away);
	}

	/** Mark in each viewer where the mouse is in the other. */
	private void mouseMoved(MouseEvent e) {
		if (!installed)
			return;
		var source = e.getSource();
		var viewer = source == first.getView() ? first : source == second.getView() ? second : null;
		if (viewer == null)
			return;
		boolean out = e.getEventType() == MouseEvent.MOUSE_EXITED;
		mouseIn = out ? null : viewer;
		mouseAt = out ? null : viewer.componentPointToImagePoint(e.getX(), e.getY(), null, false);
		showMark(viewer);
	}

	/** Mark where the mouse is, in the viewer it isn't in. */
	private void showMark(QuPathViewer viewer) {
		var other = viewer == first ? second : first;
		var mark = marks.get(other);
		if (mark == null)
			return;
		Point2D at = null;
		if (alignment != null && mouseIn == viewer && viewer.hasServer()) {
			var p = mouseAt;
			boolean near = viewer.getDownsampleFactor() <= EXACT_DS;
			var t = viewer == first ? firstToSecond(p.getX(), p.getY(), near) : secondToFirst(p.getX(), p.getY(), near);
			at = t.transform(p, null);
		}
		// No mark in the viewer the mouse is in
		var own = marks.get(viewer);
		if (own != null && own.at != null) {
			own.at = null;
			viewer.repaint();
		}
		if (!java.util.Objects.equals(mark.at, at)) {
			mark.at = at;
			other.repaint();
		}
	}

	/** A new alignment (or none): the exact places measured for the old one no longer hold. */
	private void setAlignment(SlideAlignment alignment) {
		this.alignment = alignment;
		exact.clear();
		wanted.clear();
	}

	/**
	 * From the first slide's pixels to the second's, around a point of the first: the piece's transform, moved to
	 * the exact place of the cells where that has been measured.
	 * @param ask measure what hasn't been measured yet around the point (the slides follow when it is done)
	 */
	private AffineTransform firstToSecond(double x, double y, boolean ask) {
		return firstToSecond(alignment, exact, x, y, ask ? this::want : k -> {});
	}

	private AffineTransform secondToFirst(double x, double y, boolean ask) {
		return secondToFirst(alignment, exact, x, y, ask ? this::want : k -> {});
	}

	/** {@link #firstToSecond(double, double, boolean)}, with the exact places and what to do with those missing. */
	static AffineTransform firstToSecond(SlideAlignment alignment, Map<Long, Point2D> exact, double x, double y,
			LongConsumer missing) {
		var t = alignment.pieceOnFirst(x, y).toSecond();
		var exactly = exactOnSecond(alignment, exact, x, y, missing);
		if (exactly != null) {
			var roughly = t.transform(new Point2D.Double(x, y), null);
			t.preConcatenate(AffineTransform.getTranslateInstance(exactly.getX() - roughly.getX(),
					exactly.getY() - roughly.getY()));
		}
		return t;
	}

	/** From the second slide's pixels to the first's, around a point of the second, as {@link #firstToSecond}. */
	static AffineTransform secondToFirst(SlideAlignment alignment, Map<Long, Point2D> exact, double x, double y,
			LongConsumer missing) {
		var t = new AffineTransform(alignment.pieceOnSecond(x, y).toFirst());
		var roughly = t.transform(new Point2D.Double(x, y), null);
		var p = new Point2D.Double(roughly.getX(), roughly.getY());
		// That point of the first slide is exactly somewhere else on the second: the point wanted is off by as much.
		// Again from there, as the exact places differ a little from one point to the next.
		for (int i = 0; i < 3; i++) {
			var exactly = exactOnSecond(alignment, exact, p.getX(), p.getY(), missing);
			if (exactly == null)
				break;
			var off = t.deltaTransform(new Point2D.Double(x - exactly.getX(), y - exactly.getY()), null);
			p.setLocation(p.getX() + off.getX(), p.getY() + off.getY());
		}
		t.preConcatenate(AffineTransform.getTranslateInstance(p.getX() - roughly.getX(), p.getY() - roughly.getY()));
		return t;
	}

	/**
	 * Where a point of the first slide is exactly on the second, from the places measured at the middle of the
	 * squares around it, weighted by how near they are; null if none of them could be measured.
	 */
	private static Point2D exactOnSecond(SlideAlignment alignment, Map<Long, Point2D> exact, double x, double y,
			LongConsumer missing) {
		double gx = x / CELL - 0.5, gy = y / CELL - 0.5;
		int i0 = (int)Math.floor(gx), j0 = (int)Math.floor(gy);
		double fx = gx - i0, fy = gy - j0;
		double sx = 0, sy = 0, sw = 0;
		var p = new Point2D.Double();
		for (int dj = 0; dj <= 1; dj++) {
			for (int di = 0; di <= 1; di++) {
				int i = i0 + di, j = j0 + dj;
				long key = key(i, j);
				var shift = exact.get(key);
				if (shift == null) {
					missing.accept(key);
					continue;
				}
				double w = (di == 0 ? 1 - fx : fx) * (dj == 0 ? 1 - fy : fy);
				if (shift == NONE || w <= 0)
					continue;
				// The transform measured there, at this point
				double cx = (i + 0.5) * CELL, cy = (j + 0.5) * CELL;
				p.setLocation(x + shift.getX(), y + shift.getY());
				alignment.pieceOnFirst(cx, cy).toSecond().transform(p, p);
				sx += w * p.getX();
				sy += w * p.getY();
				sw += w;
			}
		}
		return sw == 0 ? null : new Point2D.Double(sx / sw, sy / sw);
	}

	static long key(int i, int j) {
		return ((long)i << 32) | (j & 0xffffffffL);
	}

	/** Measure the exact place at the middle of a square, before the ones asked for earlier. */
	private void want(long key) {
		if (wanted.contains(key))
			return;
		wanted.addFirst(key);
		// Only what is near where the user is now
		while (wanted.size() > 16)
			wanted.removeLast();
		measureNext();
	}

	private void measureNext() {
		if (measuring || wanted.isEmpty() || alignment == null || first == null || second == null
				|| !first.hasServer() || !second.hasServer())
			return;
		long key = wanted.removeFirst();
		var found = alignment;
		var a = first.getServer();
		var b = second.getServer();
		double x = ((int)(key >> 32) + 0.5) * CELL, y = ((int)key + 0.5) * CELL;
		measuring = true;
		Thread.ofPlatform().name("tile-review-exact").daemon().start(() -> {
			Point2D shift = null;
			try {
				shift = SlideAlignment.exact(a, b, found.pieceOnFirst(x, y), x, y);
			} catch (IOException | RuntimeException e) {
				logger.debug("Could not find the exact place at ({}, {}): {}", x, y, e.getMessage());
			}
			var result = shift == null ? NONE : shift;
			Platform.runLater(() -> {
				measuring = false;
				if (found == alignment) {
					exact.put(key, result);
					// Once the squares near by are done, not after each
					if (wanted.isEmpty())
						exactChanged();
				}
				measureNext();
			});
		});
	}

	/** More exact places are known: move the follower, and the cross, to where they now say. */
	private void exactChanged() {
		if (!installed || alignment == null)
			return;
		if (link.isSelected() && leader != null && (leader == first || leader == second))
			follow(leader, leader == first ? second : first);
		if (mouseIn != null)
			showMark(mouseIn);
	}

	/** Place the slides as chosen, or as suits them when the choice is Auto. */
	private void arrange() {
		if (!installed || first == null || second == null || !first.hasServer() || !second.hasServer())
			return;
		var viewers = qupath.getViewerManager().getAllViewers();
		if (viewers.size() != 2 || !viewers.contains(first) || !viewers.contains(second)) {
			layoutText.setText("The layout is left as it is while more than two viewers are open.");
			layoutText.setVisible(true);
			return;
		}
		Boolean stacked;
		if (layout.get() == Layout.AUTO) {
			var best = bestLayout(!aligning);
			stacked = best.stacked();
			layoutText.setText(best.why());
		} else {
			stacked = layout.get() == Layout.STACKED;
			layoutText.setText("");
		}
		layoutText.setVisible(!layoutText.getText().isEmpty());
		if (stacked == null)
			return;
		if (stackedBefore == null)
			stackedBefore = isStacked();
		place(stacked);
	}

	/** Auto's choice: stacked or not (null to leave it as it is for now), and why. */
	private record Choice(Boolean stacked, String why) {}

	/**
	 * Whichever shows the slides larger, if they have about the same shape; otherwise whichever shows the tissue
	 * they share larger; otherwise side by side.
	 */
	private Choice bestLayout(boolean settled) {
		var region = qupath.getViewerManager().getRegion();
		double w = region.getWidth(), h = region.getHeight();
		if (w <= 0 || h <= 0)
			return new Choice(null, "");
		double turn = first.getRotation();
		var a = turned(new Rectangle2D.Double(0, 0, first.getServer().getWidth(), first.getServer().getHeight()), turn);
		var second = new Rectangle2D.Double(0, 0, this.second.getServer().getWidth(), this.second.getServer().getHeight());
		// As the second slide is shown: turned to follow the first, once lined up
		var b = alignment == null || Double.isNaN(alignment.outlineMatch) ? turned(second, turn)
				: turned(alignment.pieces.getFirst().toFirst().createTransformedShape(second).getBounds2D(), turn);
		double aspectA = a.getWidth() / a.getHeight(), aspectB = b.getWidth() / b.getHeight();
		if (Math.max(aspectA / aspectB, aspectB / aspectA) <= 1.25) {
			boolean stacked = stackedFits(w, h, a, b);
			return new Choice(stacked, "Auto: " + (stacked ? "top and bottom" : "side by side")
					+ ", which shows these slides larger.");
		}
		if (!settled)
			return new Choice(null, "Auto: the slides differ in shape, so this waits to see what tissue they share.");
		if (alignment != null && !Double.isNaN(alignment.outlineMatch)) {
			Rectangle2D shared = null;
			for (var piece : alignment.pieces)
				shared = shared == null ? piece.first() : shared.createUnion(piece.first());
			shared = turned(shared.createIntersection(new Rectangle2D.Double(0, 0, first.getServer().getWidth(),
					first.getServer().getHeight())), turn);
			if (shared.getWidth() > 0 && shared.getHeight() > 0) {
				boolean stacked = stackedFits(w, h, shared, shared);
				return new Choice(stacked, "Auto: " + (stacked ? "top and bottom" : "side by side")
						+ ", which shows the tissue the slides share larger.");
			}
		}
		return new Choice(false, "Auto: side by side, as the slides differ in shape and don't line up.");
	}

	/** Whether a and b show larger one above the other than side by side, in a space w by h. */
	static boolean stackedFits(double w, double h, Rectangle2D a, Rectangle2D b) {
		double side = Math.min(fit(w / 2, h, a), fit(w / 2, h, b));
		double stacked = Math.min(fit(w, h / 2, a), fit(w, h / 2, b));
		// Side by side unless clearly better
		return stacked > side * 1.05;
	}

	private static double fit(double w, double h, Rectangle2D r) {
		return Math.min(w / r.getWidth(), h / r.getHeight());
	}

	/** The size of a rectangle once turned on the screen. */
	private static Rectangle2D turned(Rectangle2D r, double rotation) {
		double c = Math.abs(Math.cos(rotation)), s = Math.abs(Math.sin(rotation));
		return new Rectangle2D.Double(0, 0, r.getWidth() * c + r.getHeight() * s, r.getWidth() * s + r.getHeight() * c);
	}

	/** Whether the two viewers are one above the other now. */
	private boolean isStacked() {
		var a = first.getView().localToScene(first.getView().getBoundsInLocal());
		var b = second.getView().localToScene(second.getView().getBoundsInLocal());
		return Math.abs(a.getMinY() - b.getMinY()) > Math.abs(a.getMinX() - b.getMinX());
	}

	/** Put the two viewers side by side, or one above the other. */
	private void place(boolean stacked) {
		var manager = qupath.getViewerManager();
		if (manager.getAllViewers().size() != 2)
			return;
		layOut();
		boolean was = isStacked();
		if (was == stacked)
			return;
		var active = manager.getActiveViewer();
		try {
			// Through a 2 x 2 grid: shrinking it moves the second slide into an empty viewer of the space left
			manager.setGridSize(2, 2);
			// QuPath counts a viewer only once it is in the window, and a new row of viewers is put there only once
			// styled, which would otherwise be at the next frame
			layOut();
			boolean room = manager.getAllViewers().stream().anyMatch(v -> v != first && v != second
					&& !v.hasServer() && v.getView().getScene() != null);
			if (room) {
				manager.setGridSize(stacked ? 2 : 1, stacked ? 1 : 2);
			} else {
				// Back as it was: no viewer has to move for that
				logger.warn("Could not place the slides {}", stacked ? "one above the other" : "side by side");
				manager.setGridSize(was ? 2 : 1, was ? 1 : 2);
			}
		} catch (RuntimeException e) {
			logger.warn("Could not place the slides {}", stacked ? "one above the other" : "side by side", e);
		}
		if (active != null && manager.getAllViewers().contains(active))
			manager.setActiveViewer(active);
		// The viewers now have other shapes: show the slides whole again, not wherever the old views land
		fitBoth();
	}

	/**
	 * Show both slides whole. Once lined up and linked, the first shows all of both slides' outlines, where one
	 * lies on the other, and the second follows; before that, each is fitted to its own viewer.
	 */
	private void fitBoth() {
		layOut();
		if (first == null || second == null || !first.hasServer() || !second.hasServer())
			return;
		if (alignment == null || !link.isSelected() || Double.isNaN(alignment.outlineMatch)) {
			first.zoomToFit();
			second.zoomToFit();
		} else {
			var both = new Rectangle2D.Double(0, 0, first.getServer().getWidth(), first.getServer().getHeight());
			var secondOutline = new Rectangle2D.Double(0, 0, second.getServer().getWidth(), second.getServer().getHeight());
			both.add(alignment.pieces.getFirst().toFirst().createTransformedShape(secondOutline).getBounds2D());
			double w = first.getView().getWidth(), h = first.getView().getHeight();
			if (w > 0 && h > 0) {
				first.setDownsampleFactor(Math.max(both.getWidth() / w, both.getHeight() / h));
				first.setCenterPixelLocation(both.getCenterX(), both.getCenterY());
			} else {
				first.zoomToFit();
			}
			placed.clear();
			leader = first;
			follow(first, second);
		}
		fittedAt = view(first);
	}

	/** Style and lay out the viewers now rather than at the next frame. */
	private void layOut() {
		var region = qupath.getViewerManager().getRegion();
		region.applyCss();
		region.layout();
	}

	/** Compare the cells of both slides in the middle of the first. */
	private void checkHere() {
		if (alignment == null || first == null || !first.hasServer() || !second.hasServer())
			return;
		double x = first.getCenterPixelX(), y = first.getCenterPixelY();
		var a = first.getServer();
		var b = second.getServer();
		var found = alignment;
		int id = generation;
		check.setDisable(true);
		checkText.setVisible(true);
		checkText.setText("Comparing the cells in the middle of the view");
		Thread.ofPlatform().name("tile-review-check").daemon().start(() -> {
			String text;
			try {
				text = verdict(SlideAlignment.checkAround(a, b, found, x, y));
			} catch (IOException | RuntimeException e) {
				logger.warn("Could not compare the cells", e);
				text = "Could not compare the cells: " + e.getMessage();
			}
			var result = text;
			Platform.runLater(() -> {
				if (id != generation)
					return;
				check.setDisable(false);
				checkText.setText(result);
			});
		});
	}

	private static String verdict(SlideAlignment.Check c) {
		var m = c.match();
		var text = new StringBuilder(String.format("Alike at %s µm per pixel: %.2f; at %s µm: %.2f; at %s µm: %.2f.%n",
				GeneralTools.formatNumber(SlideAlignment.CHECK_UM[0], 2), m[0],
				GeneralTools.formatNumber(SlideAlignment.CHECK_UM[1], 2), m[1],
				GeneralTools.formatNumber(SlideAlignment.CHECK_UM[2], 2), m[2]));
		double cells = Math.min(m[1], m[2]);
		if (c.tissue() < 0.3)
			text.append("Too little tissue in the middle of the view: move to tissue and check again.");
		else if (cells >= SlideSummary.SAME)
			text.append("The same cells: this is the same section, scanned again or copied.");
		else if (Math.max(m[1], m[2]) <= SlideSummary.DIFFERENT)
			text.append("Different cells: not the same section. If the tissue lines up as a whole, it is another "
					+ "section of the same tissue.");
		else
			text.append("Not clear: compare the cells by eye, or check another place.");
		text.append(String.format("%n(The same section scanned twice gave over 0.9 at every scale; two sections of the "
				+ "same tissue gave under 0.1 at %s µm.)", GeneralTools.formatNumber(SlideAlignment.CHECK_UM[1], 2)));
		return text.toString();
	}

	/** A cross where the mouse is in the other viewer. */
	private static class Mark extends AbstractOverlay {

		/** In this viewer's full-resolution pixels; null for none. */
		Point2D at;

		Mark(QuPathViewer viewer) {
			super(viewer.getOverlayOptions());
		}

		@Override
		public void paintOverlay(Graphics2D g2d, ImageRegion imageRegion, double downsample,
				ImageData<BufferedImage> imageData, boolean paintCompletely) {
			var point = at;
			if (point == null)
				return;
			var g = (Graphics2D)g2d.create();
			try {
				var screen = g.getTransform().transform(point, null);
				g.setTransform(new AffineTransform());
				g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
				double x = screen.getX(), y = screen.getY(), r = 9, arm = 18;
				for (int pass = 0; pass < 2; pass++) {
					g.setStroke(new BasicStroke(pass == 0 ? 4f : 2f));
					g.setColor(pass == 0 ? Color.BLACK : Color.YELLOW);
					g.draw(new Ellipse2D.Double(x - r, y - r, 2 * r, 2 * r));
					g.draw(new Line2D.Double(x - arm, y, x - r, y));
					g.draw(new Line2D.Double(x + r, y, x + arm, y));
					g.draw(new Line2D.Double(x, y - arm, x, y - r));
					g.draw(new Line2D.Double(x, y + r, x, y + arm));
				}
			} finally {
				g.dispose();
			}
		}
	}

}
