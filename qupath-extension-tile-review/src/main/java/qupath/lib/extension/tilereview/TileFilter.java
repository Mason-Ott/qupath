package qupath.lib.extension.tilereview;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Which tiles to show: those with a ticked status and, if any change is ticked, at least one of those changes.
 */
class TileFilter {

	/** Something preprocessing changed (or left alone) within a tile. */
	enum Change {
		INK("Ink masked", t -> t.value("ink") > 0),
		RBC("Red blood cells left as they were (1% or more)", t -> t.value("rbc") >= 0.01),
		NOT_NORMALISED("Not stain normalised", t -> t.value("normalised") == 0),
		WHITE("Half white or more", t -> t.value("white") >= 0.5);

		final String label;
		private final Predicate<ReviewTile> test;

		Change(String label, Predicate<ReviewTile> test) {
			this.label = label;
			this.test = test;
		}

		boolean in(ReviewTile tile) {
			return tile.hasImage() && test.test(tile);
		}
	}

	final Set<String> statuses = new HashSet<>();
	final Set<Change> changes = EnumSet.noneOf(Change.class);

	/** Says what the status of a tile is now. */
	Decisions decisions;

	boolean shows(ReviewTile tile) {
		return statuses.contains(decisions.status(tile))
				&& (changes.isEmpty() || changes.stream().anyMatch(c -> c.in(tile)));
	}

}
