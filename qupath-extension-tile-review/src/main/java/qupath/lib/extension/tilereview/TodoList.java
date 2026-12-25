package qupath.lib.extension.tilereview;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tiles somebody picked to be checked, on any number of slides: {@value #FILE} in the reviews folder, with the
 * columns slide, col and row (others are ignored). A tile is done once it has marks in the corrections folder.
 */
class TodoList {

	static final String FILE = "to-check.csv";

	/** The keys of the tiles per slide (its file name without extension), in the order of the file. */
	private final Map<String, Set<String>> tiles = new LinkedHashMap<>();
	private final Map<String, Set<String>> done = new LinkedHashMap<>();
	/** Slides that were gone through, or can't be. Tiles still open on them can't be checked. */
	private final Set<String> passed = new HashSet<>();

	/** Read the list, or return null if there is none. */
	static TodoList read(Path reviews) throws IOException {
		var file = reviews.resolve(FILE);
		if (!Files.exists(file))
			return null;
		var lines = Files.readAllLines(file).stream().filter(l -> !l.isBlank()).toList();
		if (lines.isEmpty())
			throw new IOException(FILE + " is empty");
		var header = cells(lines.getFirst().replace("\uFEFF", "")).stream().map(String::toLowerCase).toList();
		int slide = header.indexOf("slide");
		int col = header.indexOf("col");
		int row = header.indexOf("row");
		if (slide < 0 || col < 0 || row < 0)
			throw new IOException(FILE + " needs the columns slide, col and row");
		var list = new TodoList();
		for (int i = 1; i < lines.size(); i++) {
			var cells = cells(lines.get(i));
			try {
				var key = Integer.parseInt(cells.get(col)) + "_" + Integer.parseInt(cells.get(row));
				list.tiles.computeIfAbsent(cells.get(slide), s -> new LinkedHashSet<>()).add(key);
			} catch (NumberFormatException | IndexOutOfBoundsException e) {
				throw new IOException(FILE + ": can't read \"" + lines.get(i) + "\"", e);
			}
		}
		for (var name : list.tiles.keySet()) {
			var marked = new HashSet<>(new SlideFolder.Marks(SlideFolder.marks(reviews, name)).names());
			var found = new HashSet<String>();
			for (var key : list.tiles.get(name)) {
				if (marked.contains(key + ".png"))
					found.add(key);
			}
			list.done.put(name, found);
		}
		return list;
	}

	private static List<String> cells(String line) {
		return Arrays.stream(line.split(",", -1)).map(c -> c.strip().replaceAll("^\"|\"$", "")).toList();
	}

	/** The tiles of a slide that are in its review and have an image to draw on, in the order of the list. */
	List<ReviewTile> tiles(String slide, SlideReview review) {
		return tiles.getOrDefault(slide, Set.of()).stream()
				.map(key -> review.tiles.stream().filter(t -> t.key().equals(key) && t.hasImage()).findFirst().orElse(null))
				.filter(t -> t != null)
				.toList();
	}

	void setDone(String slide, String key, boolean isDone) {
		if (!tiles.getOrDefault(slide, Set.of()).contains(key))
			return;
		if (isDone)
			done.get(slide).add(key);
		else
			done.get(slide).remove(key);
	}

	/** Don't come back to a slide by itself. */
	void pass(String slide) {
		passed.add(slide);
	}

	/** The slides with tiles left to do, in the order of the list. */
	List<String> open() {
		return tiles.keySet().stream().filter(s -> left(s) > 0).toList();
	}

	/** The first slide with tiles left to do, or null. */
	String nextSlide() {
		return tiles.keySet().stream().filter(s -> !passed.contains(s) && left(s) > 0).findFirst().orElse(null);
	}

	/** How many tiles of a slide are on the list. */
	int listed(String slide) {
		return tiles.getOrDefault(slide, Set.of()).size();
	}

	int left(String slide) {
		return tiles.getOrDefault(slide, Set.of()).size() - done.getOrDefault(slide, Set.of()).size();
	}

	int size() {
		return tiles.values().stream().mapToInt(Set::size).sum();
	}

	/** What is done and left, in words. */
	String describe(String slide) {
		int left = tiles.keySet().stream().mapToInt(this::left).sum();
		long slides = tiles.keySet().stream().filter(s -> left(s) > 0).count();
		var text = String.format("%,d of %,d tiles done.", size() - left, size());
		if (left > 0)
			text += String.format(" %,d left on %,d %s", left, slides, slides == 1 ? "slide" : "slides")
					+ (left(slide) > 0 ? String.format(", %,d of them on this one.", left(slide)) : ".");
		int stuck = passed.stream().mapToInt(this::left).sum();
		if (stuck > 0)
			text += String.format("\n%,d can't be checked: the slide wasn't found, or the tile has no image. Slides: %s",
					stuck, String.join(", ", passed.stream().filter(s -> left(s) > 0).sorted().toList()));
		return text;
	}

}
