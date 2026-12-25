package qupath.lib.extension.tilereview;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.collections.transformation.SortedList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.stage.Stage;
import javafx.stage.Window;

/** A window with the pairs of slides that look like each other, and a search for more. */
class DuplicatesWindow {

	private static final Logger logger = LoggerFactory.getLogger(DuplicatesWindow.class);

	/** Scores from this up mean the pair is worth a look. */
	private static final double LOOK = 60;

	/** A pair with what is known about its slides. */
	private record Row(DuplicateFinder.Result result, SlideList.Entry first, SlideList.Entry second) {

		/** Whether the two slides are known to be of different patients. */
		boolean differentPatients() {
			return !first.patient().isEmpty() && !second.patient().isEmpty() && !first.patient().equals(second.patient());
		}
	}

	private final Supplier<Path> reviews;
	private final Supplier<Path> slides;

	private final ObservableList<Row> rows = FXCollections.observableArrayList();
	private final FilteredList<Row> shown = new FilteredList<>(rows);
	private final TableView<Row> table = new TableView<>();
	private final CheckBox different = new CheckBox("Different patients only");
	private final CheckBox likely = new CheckBox("Score 60 or more only");
	private final Button search = new Button("Search all slides");
	private final CheckBox wider = new CheckBox("Wider search");
	private final Label summary = new Label();
	/** Pairs found whose slides aren't both here. */
	private int elsewhere;
	private final Stage stage = new Stage();
	private AtomicBoolean cancel;

	/** @param compare opens two slides to compare */
	DuplicatesWindow(Window owner, Supplier<Path> reviews, Supplier<Path> slides, BiConsumer<Path, Path> compare) {
		this.reviews = reviews;
		this.slides = slides;

		column("Score", 60, r -> Double.isNaN(r.result().score()) ? "" : String.format("%3.0f", r.result().score()));
		column("Slide", 110, r -> r.first().name());
		column("Patient", 130, r -> r.first().patient());
		column("Looks like", 110, r -> r.second().name());
		column("Patient", 130, r -> r.second().patient());
		column("What it most likely is", 480, r -> r.result().verdict());

		var sorted = new SortedList<>(shown);
		sorted.comparatorProperty().bind(table.comparatorProperty());
		table.setItems(sorted);
		table.setPlaceholder(new Label("Nothing found yet. Search all slides."));
		table.setRowFactory(t -> {
			var row = new TableRow<Row>();
			row.setOnMouseClicked(e -> {
				if (e.getClickCount() == 2 && !row.isEmpty()) {
					var pair = row.getItem();
					if (pair.first().file() == null || pair.second().file() == null)
						summary.setText("One of these slides isn't in the slides folder.");
					else
						compare.accept(pair.first().file(), pair.second().file());
				}
			});
			return row;
		});

		different.setOnAction(e -> filter());
		likely.setOnAction(e -> filter());
		likely.setSelected(true);
		search.setOnAction(e -> search());
		var gap = new Region();
		HBox.setHgrow(gap, Priority.ALWAYS);
		wider.setTooltip(new Tooltip("Also compare slides that look less alike, to find other sections of the same "
				+ "tissue. It takes several times as long."));
		var top = new HBox(12, different, likely, gap, wider, search);
		top.setAlignment(Pos.CENTER_LEFT);
		top.setPadding(new Insets(8));
		summary.setPadding(new Insets(6, 8, 6, 8));

		var pane = new BorderPane(table);
		pane.setTop(top);
		pane.setBottom(summary);
		stage.initOwner(owner);
		stage.setTitle("Possible duplicates");
		stage.setScene(new Scene(pane, 1040, 560));
		filter();
	}

	void show() {
		if (stage.isShowing())
			stage.toFront();
		else
			stage.show();
		if (cancel == null)
			refresh();
	}

	private void column(String name, double width, Function<Row, String> text) {
		var column = new TableColumn<Row, String>(name);
		column.setPrefWidth(width);
		column.setCellValueFactory(c -> new ReadOnlyStringWrapper(text.apply(c.getValue())));
		table.getColumns().add(column);
	}

	/** Read the pairs found so far. */
	private void refresh() {
		var from = reviews.get();
		var folder = slides.get();
		Thread.ofPlatform().name("tile-review-duplicates-list").daemon().start(() -> {
			try {
				var entries = SlideList.read(from, folder).stream()
						.collect(Collectors.toMap(SlideList.Entry::name, Function.identity()));
				var all = DuplicateFinder.read(from);
				var found = all.stream()
						.filter(r -> entries.containsKey(r.slide()) && entries.containsKey(r.other()))
						.map(r -> new Row(r, entries.get(r.slide()), entries.get(r.other())))
						// The most alike first
						.sorted((a, b) -> Double.compare(score(b), score(a)))
						.toList();
				Platform.runLater(() -> {
					elsewhere = all.size() - found.size();
					rows.setAll(found);
					describe();
				});
			} catch (IOException | RuntimeException e) {
				logger.error("Could not list the duplicates", e);
				Platform.runLater(() -> summary.setText("Could not list the duplicates: " + e.getMessage()));
			}
		});
	}

	private static double score(Row row) {
		return Double.isNaN(row.result().score()) ? -1 : row.result().score();
	}

	private void filter() {
		shown.setPredicate(r -> (!different.isSelected() || r.differentPatients())
				&& (!likely.isSelected() || score(r) >= LOOK));
		describe();
	}

	private void describe() {
		if (cancel != null)
			return;
		summary.setText(rows.isEmpty()
				? elsewhere > 0 ? String.format("%,d pairs were found before, but their slides aren't in the slides folder.",
						elsewhere) : "Searching looks at every slide in the slides folder. It takes hours, and goes on where it stopped."
				: String.format("%,d of %,d compared pairs shown. Double-click a pair to compare the two slides.",
						shown.size(), rows.size()));
	}

	/** Search in the background, or stop searching. */
	private void search() {
		if (cancel != null) {
			cancel.set(true);
			search.setDisable(true);
			summary.setText("Stopping...");
			return;
		}
		var from = reviews.get();
		var folder = slides.get();
		var stop = new AtomicBoolean();
		boolean widely = wider.isSelected();
		cancel = stop;
		search.setText("Stop searching");
		Thread.ofPlatform().name("tile-review-duplicates-search").daemon().start(() -> {
			String problem = null;
			try {
				Map<String, Path> files = new TreeMap<>();
				for (var entry : SlideList.read(from, folder)) {
					if (entry.file() != null && entry.file().toFile().length() > 0)
						files.put(entry.name(), entry.file());
				}
				DuplicateFinder.find(from, files, widely, stop::get, text -> Platform.runLater(() -> summary.setText(text)));
			} catch (InterruptedIOException e) {
				logger.debug("Search stopped", e);
			} catch (IOException | RuntimeException e) {
				logger.error("Could not look for duplicates", e);
				problem = "The search failed: " + e.getMessage();
			}
			var error = problem;
			Platform.runLater(() -> {
				cancel = null;
				search.setText("Search all slides");
				search.setDisable(false);
				refresh();
				if (error != null)
					summary.setText(error);
			});
		});
	}

}
