package qupath.lib.extension.tilereview;

import java.util.ArrayList;
import java.util.List;

import javafx.application.Platform;
import javafx.geometry.Bounds;
import javafx.geometry.Point2D;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.ButtonBase;
import javafx.scene.control.ComboBoxBase;
import javafx.scene.control.ScrollBar;
import javafx.scene.control.Slider;
import javafx.scene.control.TextInputControl;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Path;
import javafx.scene.text.Text;

/**
 * Lets the text of labels be highlighted by dragging the mouse, and copied with Ctrl+C (Cmd+C on a Mac).
 * A drag may run over several labels. Text on buttons and other things that are clicked is left alone.
 */
class SelectableText extends StackPane {

	private static final Color HIGHLIGHT = Color.rgb(0, 120, 215, 0.35);

	/** A place in one piece of text. */
	private record Place(Text text, int index) {}

	/** The selected part of one piece of text. */
	private record Part(Text text, int start, int end) {}

	private final Region content;
	private final Pane highlights = new Pane();

	private Place anchor;
	private String selected = "";

	SelectableText(Region content) {
		this.content = content;
		highlights.setMouseTransparent(true);
		getChildren().addAll(content, highlights);
		setFocusTraversable(false);

		addEventFilter(MouseEvent.MOUSE_PRESSED, this::pressed);
		addEventFilter(MouseEvent.MOUSE_DRAGGED, this::dragged);
		addEventFilter(MouseEvent.MOUSE_MOVED, e -> setCursor(textAt(e) == null ? null : Cursor.TEXT));
		addEventFilter(KeyEvent.KEY_PRESSED, this::keyPressed);
		// Highlights would be left behind if the text moved or changed
		content.needsLayoutProperty().addListener((v, o, n) -> clear());
	}

	private void pressed(MouseEvent e) {
		if (e.getButton() != MouseButton.PRIMARY)
			return;
		clear();
		var text = textAt(e);
		anchor = text == null ? null : placeIn(text, e.getSceneX(), e.getSceneY());
		// The scroll pane around takes the focus on the same press, and Ctrl+C would go to it: take it after
		if (anchor != null)
			Platform.runLater(this::requestFocus);
	}

	private void dragged(MouseEvent e) {
		if (anchor == null)
			return;
		var texts = texts();
		var focus = nearest(texts, e.getSceneX(), e.getSceneY());
		int from = texts.indexOf(anchor.text);
		if (from < 0 || focus == null)
			return;
		int to = texts.indexOf(focus.text);
		var start = anchor;
		var end = focus;
		if (to < from || (to == from && focus.index < anchor.index)) {
			start = focus;
			end = anchor;
		}

		var parts = new ArrayList<Part>();
		for (int i = Math.min(from, to); i <= Math.max(from, to); i++) {
			var text = texts.get(i);
			int length = text.getText().length();
			int a = text == start.text ? Math.min(start.index, length) : 0;
			int b = text == end.text ? Math.min(end.index, length) : length;
			if (b > a)
				parts.add(new Part(text, a, b));
		}
		show(parts);
	}

	private void show(List<Part> parts) {
		highlights.getChildren().clear();
		var builder = new StringBuilder();
		Bounds last = null;
		for (var part : parts) {
			var path = new Path(part.text.rangeShape(part.start, part.end));
			path.setFill(HIGHLIGHT);
			path.setStroke(null);
			path.setManaged(false);
			path.getTransforms().setAll(transformToHighlights(part.text));
			highlights.getChildren().add(path);

			var bounds = sceneBounds(part.text);
			if (last != null)
				builder.append(sameRow(last, bounds) ? " " : "\n");
			builder.append(part.text.getText(), part.start, part.end);
			last = bounds;
		}
		selected = builder.toString();
	}

	private javafx.scene.transform.Transform transformToHighlights(Text text) {
		try {
			return highlights.getLocalToSceneTransform().createInverse()
					.createConcatenation(text.getLocalToSceneTransform());
		} catch (javafx.scene.transform.NonInvertibleTransformException e) {
			throw new IllegalStateException(e);
		}
	}

	private void keyPressed(KeyEvent e) {
		if (e.getCode() == KeyCode.C && e.isShortcutDown() && !selected.isEmpty()) {
			var clipboard = new ClipboardContent();
			clipboard.putString(selected);
			Clipboard.getSystemClipboard().setContent(clipboard);
			e.consume();
		}
	}

	private void clear() {
		highlights.getChildren().clear();
		selected = "";
	}

	/** The text under the mouse, or null. */
	private Text textAt(MouseEvent e) {
		for (var text : texts()) {
			if (sceneBounds(text).contains(e.getSceneX(), e.getSceneY()))
				return text;
		}
		return null;
	}

	private static Place placeIn(Text text, double sceneX, double sceneY) {
		Point2D point = text.sceneToLocal(sceneX, sceneY);
		return new Place(text, text.hitTest(point).getInsertionIndex());
	}

	/** The place in the text closest to the mouse, which may be between or beside pieces of text. */
	private static Place nearest(List<Text> texts, double x, double y) {
		Text best = null;
		double bestDy = Double.MAX_VALUE;
		double bestDx = Double.MAX_VALUE;
		for (var text : texts) {
			var b = sceneBounds(text);
			double dy = Math.max(0, Math.max(b.getMinY() - y, y - b.getMaxY()));
			double dx = Math.max(0, Math.max(b.getMinX() - x, x - b.getMaxX()));
			if (dy < bestDy || (dy == bestDy && dx < bestDx)) {
				best = text;
				bestDy = dy;
				bestDx = dx;
			}
		}
		return best == null ? null : placeIn(best, x, y);
	}

	/** All the text that can be selected, in the order it is read. */
	private List<Text> texts() {
		var texts = new ArrayList<Text>();
		collect(content, texts);
		texts.sort((a, b) -> {
			var first = sceneBounds(a);
			var second = sceneBounds(b);
			return sameRow(first, second)
					? Double.compare(first.getMinX(), second.getMinX())
					: Double.compare(first.getMinY(), second.getMinY());
		});
		return texts;
	}

	private static void collect(Node node, List<Text> texts) {
		if (!node.isVisible() || node instanceof ButtonBase || node instanceof TextInputControl
				|| node instanceof ComboBoxBase || node instanceof Slider || node instanceof ScrollBar
				|| node.getStyleClass().contains("title") || node.getStyleClass().contains("choice-box"))
			return;
		if (node instanceof Text text) {
			if (text.getText() != null && !text.getText().isBlank())
				texts.add(text);
		} else if (node instanceof Parent parent) {
			for (var child : parent.getChildrenUnmodifiable())
				collect(child, texts);
		}
	}

	private static Bounds sceneBounds(Node node) {
		return node.localToScene(node.getBoundsInLocal());
	}

	private static boolean sameRow(Bounds a, Bounds b) {
		return a.getCenterY() > b.getMinY() && a.getCenterY() < b.getMaxY();
	}

}
