package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import javax.imageio.ImageIO;

import com.google.gson.GsonBuilder;

/**
 * What the user says should have happened to the tiles of one slide. Kept apart from the review, so making the
 * review again never touches it. Read by STAMP's scripts/score_tile_rules.py.
 * <p>
 * The folder has corrections.json, and a [col]_[row].png per tile with corrected marks ({@link #MASKED},
 * {@link #BLOOD}, or 0 for the rest).
 */
class Corrections {

	/** Not tissue (ink, a fold, debris): should be masked. */
	static final int MASKED = 1;
	/** Red blood cells: kept, but left out of the stain normalisation. */
	static final int BLOOD = 2;

	/** What should happen to a tile, whatever the rules did. */
	enum Verdict {
		KEEP, DROP, UNSURE;

		String id() {
			return name().toLowerCase();
		}
	}

	record Answer(Verdict verdict, String reason) {}

	private static final int FORMAT = 1;
	private static final int SAMPLE_PER_RESULT = 5;
	private static final int SAMPLE_KEPT = 10;

	// Field names are those of the JSON file
	private static class Tile {
		int col;
		int row;
		String verdict;
		String reason;
		String time;
	}

	private static class Sampled {
		int col;
		int row;
		/** The result the tile was drawn from, and how many tiles had that result then. */
		String stratum;
		int stratum_size;
	}

	private static class Content {
		int format = FORMAT;
		String slide;
		int width;
		int height;
		int tile_px;
		List<Sampled> sample = new ArrayList<>();
		List<Tile> tiles = new ArrayList<>();
	}

	private final Path folder;
	private final SlideReview review;
	private final Content content;
	private final Map<String, Tile> answers = new LinkedHashMap<>();
	private final Map<String, Boolean> hasMask = new HashMap<>();

	/**
	 * Read the corrections of a slide, or start without any.
	 *
	 * @throws IOException if there are corrections that can't be used with this review. They must not be
	 *         overwritten then.
	 */
	Corrections(Path folder, SlideReview review) throws IOException {
		this.folder = folder;
		this.review = review;
		var file = folder.resolve("corrections.json");
		if (!Files.exists(file)) {
			content = new Content();
			content.slide = review.slide;
			content.width = review.width;
			content.height = review.height;
			content.tile_px = review.tilePx;
			return;
		}
		try {
			content = new GsonBuilder().create().fromJson(Files.readString(file), Content.class);
		} catch (RuntimeException e) {
			throw new IOException(file + " can't be read: " + e.getMessage(), e);
		}
		if (content == null || content.format != FORMAT)
			throw new IOException(file + " is empty or from another version");
		if (content.width != review.width || content.height != review.height || content.tile_px != review.tilePx)
			throw new IOException("The corrections of this slide were made with another tile size ("
					+ content.tile_px + " instead of " + review.tilePx + " pixels)");
		for (var tile : content.tiles)
			answers.put(tile.col + "_" + tile.row, tile);
	}

	/** The answer for a tile, or null. */
	Answer get(ReviewTile tile) {
		var answer = answers.get(tile.key());
		return answer == null ? null : new Answer(Verdict.valueOf(answer.verdict.toUpperCase()), answer.reason);
	}

	/** Set the answer for a tile, or remove it with null, and save. */
	void set(ReviewTile tile, Answer answer) throws IOException {
		var old = answers.get(tile.key());
		if (answer == null) {
			answers.remove(tile.key());
		} else {
			var entry = new Tile();
			entry.col = tile.col();
			entry.row = tile.row();
			entry.verdict = answer.verdict().id();
			entry.reason = answer.reason();
			entry.time = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
			answers.put(tile.key(), entry);
		}
		try {
			save();
		} catch (IOException e) {
			// What is shown must be what is on disk
			if (old == null)
				answers.remove(tile.key());
			else
				answers.put(tile.key(), old);
			throw e;
		}
	}

	int count() {
		return answers.size();
	}

	private Path maskFile(ReviewTile tile) {
		return folder.resolve(tile.key() + ".png");
	}

	boolean hasMask(ReviewTile tile) {
		return hasMask.computeIfAbsent(tile.key(), k -> Files.exists(maskFile(tile)));
	}

	/** The corrected marks, or null if there are none. */
	BufferedImage readMask(ReviewTile tile) throws IOException {
		return Files.exists(maskFile(tile)) ? ImageIO.read(maskFile(tile).toFile()) : null;
	}

	/** Save a corrected mask, or remove it with null. */
	void setMask(ReviewTile tile, BufferedImage mask) throws IOException {
		if (mask == null) {
			Files.deleteIfExists(maskFile(tile));
		} else {
			// The JSON has the size of the grid, which the masks can't be used without
			save();
			var temp = Files.createTempFile(folder, ".mask", ".tmp");
			ImageIO.write(mask, "png", temp.toFile());
			move(temp, maskFile(tile));
		}
		hasMask.put(tile.key(), mask != null);
	}

	/**
	 * The tiles of the random check: a few of every result, in random order. Drawn once per slide, so a new
	 * review doesn't change them.
	 */
	List<ReviewTile> sample() throws IOException {
		if (content.sample.isEmpty()) {
			var random = new Random(review.slide.hashCode());
			var chosen = new ArrayList<Sampled>();
			for (var status : review.counts.keySet()) {
				var tiles = new ArrayList<>(review.tiles.stream().filter(t -> t.status().equals(status)).toList());
				Collections.shuffle(tiles, random);
				int n = Math.min(tiles.size(), status.equals("kept") ? SAMPLE_KEPT : SAMPLE_PER_RESULT);
				for (var tile : tiles.subList(0, n)) {
					var entry = new Sampled();
					entry.col = tile.col();
					entry.row = tile.row();
					entry.stratum = status;
					entry.stratum_size = tiles.size();
					chosen.add(entry);
				}
			}
			// Mixed, so the order doesn't tell what the rules decided
			Collections.shuffle(chosen, random);
			content.sample = chosen;
			save();
		}
		return content.sample.stream()
				.map(s -> review.tileAt((s.col + 0.5) * review.tilePx, (s.row + 0.5) * review.tilePx))
				.toList();
	}

	private void save() throws IOException {
		Files.createDirectories(folder);
		content.tiles = new ArrayList<>(answers.values());
		var temp = Files.createTempFile(folder, ".corrections", ".tmp");
		Files.writeString(temp, new GsonBuilder().setPrettyPrinting().create().toJson(content));
		move(temp, folder.resolve("corrections.json"));
	}

	private static void move(Path from, Path to) throws IOException {
		Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
	}

}
