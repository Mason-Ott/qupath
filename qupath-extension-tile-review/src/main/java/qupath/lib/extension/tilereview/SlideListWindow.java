package qupath.lib.extension.tilereview;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javafx.application.Platform;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.collections.transformation.SortedList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.stage.Stage;
import javafx.stage.Window;

/** A window with a table of the slides: which are checked and flagged, and a way to open them. */
class SlideListWindow {

	private static final Logger logger = LoggerFactory.getLogger(SlideListWindow.class);

	private enum Show {
		ALL("All slides", e -> true),
		TO_CHECK("Tiles to check", e -> e.left() > 0),
		CHECKED("With checked tiles", e -> e.checked() > 0),
		FLAGGED("Flagged", e -> !e.flags().isEmpty()),
		NO_REVIEW("Without a review", e -> !e.reviewed());

		final String label;
		final Predicate<SlideList.Entry> test;

		Show(String label, Predicate<SlideList.Entry> test) {
			this.label = label;
			this.test = test;
		}

		@Override
		public String toString() {
			return label;
		}
	}

	private final Supplier<Path> reviews;
	private final Supplier<Path> slides;

	private final ObservableList<SlideList.Entry> entries = FXCollections.observableArrayList();
	private final FilteredList<SlideList.Entry> shown = new FilteredList<>(entries);
	private final TableView<SlideList.Entry> table = new TableView<>();
	private final TextField search = new TextField();
	private final ComboBox<Show> show = new ComboBox<>();
	private final Label summary = new Label();
	private final Stage stage = new Stage();
	private int reading;

	/**
	 * @param open opens a slide
	 * @param chooseSlides asks for the folder with the slides
	 * @param export exports slides; the second argument says whether these are all of them
	 */
	SlideListWindow(Window owner, Supplier<Path> reviews, Supplier<Path> slides, Consumer<Path> open,
			Runnable chooseSlides, BiConsumer<List<SlideList.Entry>, Boolean> export,
			Runnable duplicates) {
		this.reviews = reviews;
		this.slides = slides;

		column("Slide", 130, SlideList.Entry::name, v -> v);
		column("Patient", 150, SlideList.Entry::patient, v -> v);
		column("Review", 70, e -> e.reviewed() ? 1 : 0, v -> v == 1 ? "yes" : "");
		column("Kept tiles", 90, e -> e.kept() == null ? -1 : e.kept(), v -> v < 0 ? "" : String.format("%,d", v));
		column("Checked", 80, SlideList.Entry::checked, v -> v == 0 ? "" : String.format("%,d", v));
		var toCheck = column("To check", 90, SlideList.Entry::left, v -> "");
		// "2 of 5", and "done" when none of the listed tiles are left
		toCheck.setCellFactory(c -> new TableCell<>() {
			@Override
			protected void updateItem(Integer left, boolean empty) {
				super.updateItem(left, empty);
				var entry = empty || getTableRow() == null ? null : getTableRow().getItem();
				setText(entry == null || entry.listed() == 0 ? ""
						: entry.left() == 0 ? "done" : entry.left() + " of " + entry.listed());
			}
		});
		column("Flags", 300, e -> String.join(", ", e.flags()), v -> v);

		var sorted = new SortedList<>(shown);
		sorted.comparatorProperty().bind(table.comparatorProperty());
		table.setItems(sorted);
		table.setRowFactory(t -> {
			var row = new TableRow<SlideList.Entry>();
			row.setOnMouseClicked(e -> {
				if (e.getClickCount() == 2 && !row.isEmpty())
					open(row.getItem(), open);
			});
			return row;
		});
		table.setOnKeyPressed(e -> {
			var selected = table.getSelectionModel().getSelectedItem();
			if (e.getCode() == KeyCode.ENTER && selected != null)
				open(selected, open);
		});
		table.setPlaceholder(new Label("No slides. Choose the folder with your slides."));

		search.setPromptText("Search slide, patient or flag");
		search.textProperty().addListener((v, o, n) -> filter());
		show.getItems().setAll(Show.values());
		show.setValue(Show.ALL);
		show.valueProperty().addListener((v, o, n) -> filter());
		var folder = new Button("Slides folder...");
		folder.setOnAction(e -> {
			chooseSlides.run();
			refresh();
		});
		var again = new Button("Refresh");
		again.setOnAction(e -> refresh());
		HBox.setHgrow(search, Priority.ALWAYS);
		table.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
		var selected = new Button("Export selected...");
		selected.setTooltip(new Tooltip("Ctrl or Shift and click to select several"));
		selected.setOnAction(e -> export.accept(List.copyOf(table.getSelectionModel().getSelectedItems()), false));
		var all = new Button("Export all...");
		all.setOnAction(e -> export.accept(List.copyOf(entries), true));
		var alike = new Button("Duplicates...");
		alike.setOnAction(e -> duplicates.run());
		var top = new HBox(8, search, show, folder, again, selected, all, alike);
		top.setAlignment(Pos.CENTER_LEFT);
		top.setPadding(new Insets(8));
		summary.setPadding(new Insets(6, 8, 6, 8));

		var pane = new BorderPane(table);
		pane.setTop(top);
		pane.setBottom(summary);
		stage.initOwner(owner);
		stage.setTitle("Slides");
		stage.setScene(new Scene(pane, 1080, 620));
		// Marks and flags are made while this is behind the main window
		stage.focusedProperty().addListener((v, o, n) -> {
			if (n)
				refresh();
		});
	}

	void show() {
		if (stage.isShowing())
			stage.toFront();
		else
			stage.show();
		refresh();
	}

	private <T extends Comparable<? super T>> TableColumn<SlideList.Entry, T> column(String name, double width,
			Function<SlideList.Entry, T> value, Function<T, String> text) {
		var column = new TableColumn<SlideList.Entry, T>(name);
		column.setPrefWidth(width);
		column.setCellValueFactory(c -> new ReadOnlyObjectWrapper<>(value.apply(c.getValue())));
		column.setComparator(Comparator.naturalOrder());
		column.setCellFactory(c -> new TableCell<>() {
			@Override
			protected void updateItem(T item, boolean empty) {
				super.updateItem(item, empty);
				setText(empty || item == null ? "" : text.apply(item));
			}
		});
		table.getColumns().add(column);
		return column;
	}

	private void open(SlideList.Entry entry, Consumer<Path> open) {
		if (entry.file() == null)
			summary.setText(entry.name() + " isn't in the slides folder.");
		else
			open.accept(entry.file());
	}

	/** Read everything again in the background. */
	void refresh() {
		int id = ++reading;
		var from = reviews.get();
		var folder = slides.get();
		summary.setText("Reading...");
		Thread.ofPlatform().name("tile-review-list").daemon().start(() -> {
			List<SlideList.Entry> found = List.of();
			String problem = null;
			try {
				found = SlideList.read(from, folder);
			} catch (IOException | RuntimeException e) {
				logger.error("Could not list the slides", e);
				problem = "Could not list the slides: " + e.getMessage();
			}
			var result = found;
			var error = problem;
			Platform.runLater(() -> {
				if (id != reading)
					return;
				var selected = table.getSelectionModel().getSelectedItems().stream().filter(e -> e != null)
						.map(SlideList.Entry::name).collect(Collectors.toSet());
				table.getSelectionModel().clearSelection();
				entries.setAll(result);
				for (var entry : table.getItems()) {
					if (selected.contains(entry.name()))
						table.getSelectionModel().select(entry);
				}
				describe();
				if (error != null)
					summary.setText(error);
			});
		});
	}

	private void filter() {
		var text = search.getText().strip().toLowerCase(Locale.ROOT);
		shown.setPredicate(e -> show.getValue().test.test(e)
				&& (e.name() + " " + e.patient() + " " + String.join(" ", e.flags())).toLowerCase(Locale.ROOT)
						.contains(text));
		describe();
	}

	private void describe() {
		int listed = entries.stream().mapToInt(SlideList.Entry::listed).sum();
		var text = String.format("%,d of %,d slides shown · %,d with a review · %,d flagged", shown.size(),
				entries.size(), entries.stream().filter(SlideList.Entry::reviewed).count(),
				entries.stream().filter(e -> !e.flags().isEmpty()).count());
		if (listed > 0)
			text += String.format(" · %,d of %,d listed tiles done",
					listed - entries.stream().mapToInt(SlideList.Entry::left).sum(), listed);
		summary.setText(text + " · Double-click a slide to open it.");
	}

}
