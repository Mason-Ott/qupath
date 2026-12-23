package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What happens to every tile of a slide with the thresholds and the version (the rules' or the user's marks)
 * chosen now. With the config's thresholds and the rules' marks, that is what the review says.
 */
class Decisions {

	private final SlideReview review;
	/** Share of tissue the user's marks leave, for the corrected tiles, with the config's glass. */
	private final Map<String, Double> corrected = new HashMap<>();
	private final double configLeast;
	private final int configCutoff;

	private double least;
	private int cutoff;
	private boolean mine;
	private final String[] statuses;

	Decisions(SlideReview review) {
		this.review = review;
		var value = review.filters.get("min_tissue_after_masking");
		configLeast = value == null || value.isJsonNull() ? 0 : value.getAsDouble();
		value = review.filters.get("background_cutoff");
		configCutoff = value == null || value.isJsonNull() ? 220 : value.getAsInt();
		least = configLeast;
		cutoff = configCutoff;
		statuses = new String[review.columns * review.rows];
		update();
	}

	double configLeast() {
		return configLeast;
	}

	int configCutoff() {
		return configCutoff;
	}

	/** Whether the thresholds are those the review was made with. */
	boolean isConfig() {
		return least == configLeast && cutoff == configCutoff;
	}

	/**
	 * @param least the least share of tissue to keep a tile
	 * @param cutoff the grey value from which a pixel is glass, one of the review's cutoffs
	 */
	void setThresholds(double least, int cutoff) {
		this.least = least;
		this.cutoff = cutoff;
		update();
	}

	/** Use the user's marks (true) or the rules'. */
	void setMine(boolean mine) {
		this.mine = mine;
		update();
	}

	/** @param tissue the share of tissue the user's marks leave, or null if the tile has none */
	void setCorrected(ReviewTile tile, Double tissue) {
		if (tissue == null)
			corrected.remove(tile.key());
		else
			corrected.put(tile.key(), tissue);
		update();
	}

	/** The same for many tiles. */
	void setCorrected(Map<ReviewTile, Double> tissue) {
		tissue.forEach((tile, share) -> {
			if (share != null)
				corrected.put(tile.key(), share);
		});
		update();
	}

	/** The share of tissue the user's marks leave, or null if there are none. Reads two small images. */
	static Double readCorrected(SlideReview review, Corrections corrections, ReviewTile tile) throws IOException {
		var marks = corrections.readMask(tile);
		if (marks == null || !tile.hasImage())
			return null;
		BufferedImage found = review.readMask(tile);
		if (marks.getWidth() != found.getWidth() || marks.getHeight() != found.getHeight())
			return null;
		return TileWindow.tissueShare(found, marks);
	}

	String status(ReviewTile tile) {
		return statuses[index(tile)];
	}

	Map<String, Integer> counts() {
		var counts = new LinkedHashMap<String, Integer>();
		for (var tile : review.tiles)
			counts.merge(status(tile), 1, Integer::sum);
		return counts;
	}

	/** How many tiles have another result than in the review. */
	long changed() {
		return review.tiles.stream().filter(t -> !status(t).equals(t.status())).count();
	}

	private int index(ReviewTile tile) {
		return tile.row() * review.columns + tile.col();
	}

	private void update() {
		for (var tile : review.tiles)
			statuses[index(tile)] = decide(tile);
	}

	private String decide(ReviewTile tile) {
		// Edges, background and the like don't depend on the tissue
		if (!tile.hasImage() || !Corrections.isAboutTissue(tile.status()) && !review.otherwise.contains(tile.status()))
			return tile.status();
		var own = mine ? corrected.get(tile.key()) : null;
		if (own == null && isConfig())
			return tile.status();
		double tissue = tissue(tile);
		if (own != null) {
			// The user's marks don't say what is glass at another cutoff: assume it takes the same share of what is left
			double before = tile.values().getOrDefault("tissue_" + configCutoff, 0.0);
			tissue = cutoff == configCutoff || before == 0 ? own : Math.min(1, own * tissue / before);
		}
		if (tissue < least)
			return Corrections.TOO_LITTLE;
		int reason = (int)tile.value("otherwise");
		if (reason > 0)
			return review.otherwise.get(reason - 1);
		// A review from before this was measured: only what the rules said themselves is known
		return Corrections.isAboutTissue(tile.status()) ? Corrections.KEPT : tile.status();
	}

	private double tissue(ReviewTile tile) {
		var value = tile.values().get("tissue_" + cutoff);
		if (value == null)
			value = tile.values().get("tissue");
		return value != null ? value : 1 - tile.value("ink") - tile.value("glass");
	}

}
