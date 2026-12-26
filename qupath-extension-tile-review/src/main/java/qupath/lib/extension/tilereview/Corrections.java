package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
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
 * They are corrections.json and a [col]_[row].png per tile (see {@link SlideFolder} for where), with corrected marks: what is not tissue ({@link #MASKED},
 * {@link #BLACK_PEN}, {@link #COLOURED_PEN} or {@link #FOLD}), {@link #BLOOD}, or 0 for the rest. STAMP's
 * review_marks.py has the same values.
 */
class Corrections {

	/** Not tissue, of no named kind: debris, fibres, and what the rules mark. Should be masked. */
	static final int MASKED = 1;
	/** Red blood cells: kept, but left out of the stain normalisation. */
	static final int BLOOD = 2;
	/** Not tissue: black pen. */
	static final int BLACK_PEN = 3;
	/** Not tissue: blue, green or red pen. */
	static final int COLOURED_PEN = 4;
	/** Not tissue: folded tissue. */
	static final int FOLD = 5;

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

	private final SlideFolder.Marks files;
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
	Corrections(Path path, SlideReview review) throws IOException {
		this.files = new SlideFolder.Marks(path);
		this.review = review;
		for (var name : files.names()) {
			if (name.matches("\\d+_\\d+\\.png"))
				checked.add(name.substring(0, name.length() - 4));
		}
		var json = files.read("corrections.json");
		if (json == null) {
			content = new Content();
			content.slide = review.slide;
			content.width = review.width;
			content.height = review.height;
			content.tile_px = review.tilePx;
			return;
		}
		try {
			content = new GsonBuilder().create().fromJson(new String(json, StandardCharsets.UTF_8), Content.class);
		} catch (RuntimeException e) {
			throw new IOException("The corrections in " + files + " can't be read: " + e.getMessage(), e);
		}
		if (content == null || content.format != FORMAT)
			throw new IOException("The corrections in " + files + " are empty or from another version");
		if (content.width != review.width || content.height != review.height || content.tile_px != review.tilePx)
			throw new IOException("The corrections of this slide were made with another tile size ("
					+ content.tile_px + " instead of " + review.tilePx + " pixels)");
	}

	/** Whether a mark is of one of the kinds that are masked. */
	static boolean isMasked(int mark) {
		return mark == MASKED || mark >= BLACK_PEN && mark <= FOLD;
	}

	static boolean isAboutTissue(String status) {
		return status.equals(KEPT) || status.equals(TOO_LITTLE);
	}

	/** How many tiles the user checked. */
	int count() {
		return checked.size();
	}

	private static String maskName(ReviewTile tile) {
		return tile.key() + ".png";
	}

	/** Whether the user checked the tile: its marks were changed or confirmed. */
	boolean hasMask(ReviewTile tile) {
		return checked.contains(tile.key());
	}

	/** The corrected marks, or null if there are none. */
	BufferedImage readMask(ReviewTile tile) throws IOException {
		var data = files.read(maskName(tile));
		return data == null ? null : ImageIO.read(new ByteArrayInputStream(data));
	}

	/** Save a corrected mask, or remove it with null. */
	void setMask(ReviewTile tile, BufferedImage mask) throws IOException {
		if (mask == null) {
			files.write(maskName(tile), null);
			checked.remove(tile.key());
		} else {
			// The JSON has the size of the grid, which the masks can't be used without
			save();
			var bytes = new ByteArrayOutputStream();
			ImageIO.write(mask, "png", bytes);
			files.write(maskName(tile), bytes.toByteArray());
			checked.add(tile.key());
		}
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
		var json = new GsonBuilder().setPrettyPrinting().create().toJson(content);
		files.write("corrections.json", json.getBytes(StandardCharsets.UTF_8));
	}

}
