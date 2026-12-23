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
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javafx.application.Platform;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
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
import javafx.scene.control.Tooltip;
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
import javafx.scene.layout.VBox;
import javafx.scene.text.TextAlignment;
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
	private final ScrollPane root = new ScrollPane(content);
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

	/** True from opening the second slide until it is closed. */
	private final BooleanProperty active = new SimpleBooleanProperty(false);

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
	private boolean installed;
	/** Set while this turns the link on or off, so that it isn't taken as the user lining up by hand. */
	private boolean quiet;

	/** Viewers that take dropped slides. */
	private final Set<Node> dropTargets = Collections.newSetFromMap(new WeakHashMap<>());
	private Region dropHint;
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
		summary.getChildren().setAll(heading("How alike"), scoreRow, rows, scanHeading, scan, scanNote);

		comparing.getChildren().setAll(status, busyRow, summary,
				new Separator(), new HBox(8, link, again),
				small("Turn off Linked to move one slide alone, to line them up better by hand; turning it on again "
						+ "keeps them as they are then. A yellow cross shows where the mouse is, on the other slide."),
				here,
				new Separator(), check, checkText, new Separator(), close);
		for (var node : List.<Node>of(status, busyRow, here, checkText, comparing, summary, scanNote))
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
		}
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
				viewer.repaint();
			}
			qupath.getViewerManager().setSynchronizeViewers(qupathSync);
		}
		var viewer = second;
		second = null;
		alignment = null;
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
		int id = ++generation;
		cancelled = false;
		alignment = null;
		setLinked(false);
		checkText.setVisible(false);
		summary.setVisible(false);
		busy(true, "Lining up the slides");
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
					return;
				}
				// Linked straight away: the slides can be looked at while the rest is worked out
				alignment = result;
				setStatus("");
				placed.clear();
				setLinked(true);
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

	private void showSummary(SlideSummary result) {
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
		if (dropTargets.add(view))
			view.addEventFilter(DragEvent.ANY, drag);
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
		if (type == DragEvent.DRAG_EXITED) {
			hideDropHint();
			return;
		}
		if (type != DragEvent.DRAG_OVER && type != DragEvent.DRAG_DROPPED)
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
		if (drop == Drop.REPLACE)
			return;
		e.setDropCompleted(true);
		e.consume();
		Platform.runLater(() -> dropped(viewer, drop, slide));
	}

	private void dropped(QuPathViewer viewer, Drop drop, Path slide) {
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
			alignment = alignment == null ? SlideAlignment.manual(byHand)
					: alignment.replace(alignment.pieceOnFirst(first.getCenterPixelX(), first.getCenterPixelY()), byHand);
			setStatus("");
			placed.clear();
			follow(first, second);
			summarizeAgain();
			return;
		}
		placed.clear();
		follow(first, second);
	}

	/** Whether the second slide is shown where linking would put it. */
	private boolean shownTogether() {
		double x = first.getCenterPixelX(), y = first.getCenterPixelY();
		var t = alignment.pieceOnFirst(x, y).toSecond();
		var at = t.transform(new Point2D.Double(x, y), null);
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
		// From the leader's pixels to the follower's
		var t = leader == first ? alignment.pieceOnFirst(x, y).toSecond() : alignment.pieceOnSecond(x, y).toFirst();
		var to = follow(view(leader), t);
		follower.setRotation(to.rotation());
		follower.setDownsampleFactor(to.downsample());
		follower.setCenterPixelLocation(to.x(), to.y());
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
		var other = viewer == first ? second : first;
		var mark = marks.get(other);
		if (mark == null)
			return;
		Point2D at = null;
		if (alignment != null && e.getEventType() != MouseEvent.MOUSE_EXITED && viewer.hasServer()) {
			var p = viewer.componentPointToImagePoint(e.getX(), e.getY(), null, false);
			var t = viewer == first ? alignment.pieceOnFirst(p.getX(), p.getY()).toSecond()
					: alignment.pieceOnSecond(p.getX(), p.getY()).toFirst();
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
