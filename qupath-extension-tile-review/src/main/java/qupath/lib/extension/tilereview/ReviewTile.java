package qupath.lib.extension.tilereview;

import java.util.Map;

/**
 * One tile of the grid.
 *
 * @param col grid column
 * @param row grid row
 * @param x left edge in full-resolution pixels
 * @param y top edge in full-resolution pixels
 * @param status what happened to the tile, e.g. "kept" or "blurred"
 * @param values the numeric columns that are filled in for this tile
 */
record ReviewTile(int col, int row, int x, int y, String status, Map<String, Double> values) {

	/** True if preprocessing rendered this tile, so there is a final image and a mask. */
	boolean hasImage() {
		return values.containsKey("normalised");
	}

	double value(String name) {
		return values.getOrDefault(name, 0.0);
	}

	String key() {
		return col + "_" + row;
	}

}
