package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import javax.imageio.ImageIO;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;

/**
 * What the user says should be marked on the tiles of one slide. Kept apart from the review, so making the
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

	/** The results that depend on how much tissue the marks leave. */
	static final String KEPT = "kept";
	static final String TOO_LITTLE = "too little tissue";

	private static final int FORMAT = 1;
	private static final int SAMPLE_DROPPED = 5;
	private static final int SAMPLE_KEPT = 10;

	// Field names are those of the JSON file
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
		/** Keep/drop answers from when they were asked for. No longer used, but not thrown away. */
		JsonArray tiles = new JsonArray();
	}

	private final Path folder;
	private final SlideReview review;
	private final Content content;
	/** The tiles with a saved mask: those the user checked. */
	private final Set<String> checked = new HashSet<>();

	/**
	 * Read the corrections of a slide, or start without any.
	 *
	 * @throws IOException if there are corrections that can't be used with this review. They must not be
	 *         overwritten then.
	 */
	Corrections(Path folder, SlideReview review) throws IOException {
		this.folder = folder;
		this.review = review;
		if (Files.isDirectory(folder)) {
			try (var files = Files.newDirectoryStream(folder, "*_*.png")) {
				for (var file : files) {
					var name = file.getFileName().toString();
					checked.add(name.substring(0, name.length() - 4));
				}
			}
		}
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
	}

	static boolean isAboutTissue(String status) {
		return status.equals(KEPT) || status.equals(TOO_LITTLE);
	}

	/** How many tiles the user checked. */
	int count() {
		return checked.size();
	}

	private Path maskFile(ReviewTile tile) {
		return folder.resolve(tile.key() + ".png");
	}

	/** Whether the user checked the tile: its marks were changed or confirmed. */
	boolean hasMask(ReviewTile tile) {
		return checked.contains(tile.key());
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
		if (mask == null)
			checked.remove(tile.key());
		else
			checked.add(tile.key());
	}

	/**
	 * The tiles of the random check: a few kept and a few with too little tissue, in random order.
	 * Drawn once per slide, so a new review doesn't change them.
	 */
	List<ReviewTile> sample() throws IOException {
		if (content.sample.isEmpty()) {
			var random = new Random(review.slide.hashCode());
			var chosen = new ArrayList<Sampled>();
			for (var status : List.of(KEPT, TOO_LITTLE)) {
				var tiles = new ArrayList<>(review.tiles.stream()
						.filter(t -> t.status().equals(status) && t.hasImage())
						.toList());
				Collections.shuffle(tiles, random);
				int n = Math.min(tiles.size(), status.equals(KEPT) ? SAMPLE_KEPT : SAMPLE_DROPPED);
				for (var tile : tiles.subList(0, n)) {
					var entry = new Sampled();
					entry.col = tile.col();
					entry.row = tile.row();
					entry.stratum = status;
					entry.stratum_size = tiles.size();
					chosen.add(entry);
				}
			}
			// Mixed, so stopping halfway leaves some of both
			Collections.shuffle(chosen, random);
			content.sample = chosen;
			save();
		}
		return content.sample.stream()
				.map(s -> review.tileAt((s.col + 0.5) * review.tilePx, (s.row + 0.5) * review.tilePx))
				// Those drawn before could have had any result
				.filter(t -> t != null && t.hasImage() && isAboutTissue(t.status()))
				.toList();
	}

	private void save() throws IOException {
		Files.createDirectories(folder);
		var temp = Files.createTempFile(folder, ".corrections", ".tmp");
		Files.writeString(temp, new GsonBuilder().setPrettyPrinting().create().toJson(content));
		move(temp, folder.resolve("corrections.json"));
	}

	private static void move(Path from, Path to) throws IOException {
		Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
	}

}
