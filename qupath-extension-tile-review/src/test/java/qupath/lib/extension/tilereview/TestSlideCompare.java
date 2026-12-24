package qupath.lib.extension.tilereview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.geom.AffineTransform;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.util.HashMap;
import java.util.Random;

import org.junit.jupiter.api.Test;

class TestSlideCompare {

	/** Where QuPath's viewer shows an image pixel, from the middle of the screen. */
	private static Point2D screen(SlideCompare.View v, Point2D p) {
		var t = new AffineTransform();
		t.scale(1 / v.downsample(), 1 / v.downsample());
		t.translate(-v.x(), -v.y());
		t.rotate(v.rotation(), v.x(), v.y());
		return t.transform(p, null);
	}

	private static AffineTransform randomSimilarity(Random random) {
		var t = AffineTransform.getTranslateInstance(random.nextDouble() * 1e5, random.nextDouble() * 1e5);
		t.rotate(random.nextDouble() * 2 * Math.PI);
		double s = 0.5 + random.nextDouble() * 2;
		t.scale(s, s);
		t.translate(-random.nextDouble() * 1e5, -random.nextDouble() * 1e5);
		return t;
	}

	@Test
	void followerShowsTheSamePlaceAtTheSameSpot() {
		var random = new Random(1);
		for (int i = 0; i < 200; i++) {
			var leader = new SlideCompare.View(random.nextDouble() * 1e5, random.nextDouble() * 1e5,
					0.25 + random.nextDouble() * 60, random.nextDouble() * 2 * Math.PI);
			var t = randomSimilarity(random);
			var follower = SlideCompare.follow(leader, t);
			for (int j = 0; j < 5; j++) {
				var p = new Point2D.Double(leader.x() + random.nextGaussian() * 2000, leader.y() + random.nextGaussian() * 2000);
				var onLeader = screen(leader, p);
				var onFollower = screen(follower, t.transform(p, null));
				assertEquals(onLeader.getX(), onFollower.getX(), 1e-6);
				assertEquals(onLeader.getY(), onFollower.getY(), 1e-6);
			}
		}
	}

	@Test
	void linkingByHandKeepsBothViews() {
		var random = new Random(2);
		for (int i = 0; i < 200; i++) {
			var first = new SlideCompare.View(random.nextDouble() * 1e5, random.nextDouble() * 1e5,
					0.25 + random.nextDouble() * 60, random.nextDouble() * 2 * Math.PI);
			var second = new SlideCompare.View(random.nextDouble() * 1e5, random.nextDouble() * 1e5,
					0.25 + random.nextDouble() * 60, random.nextDouble() * 2 * Math.PI);
			var toFirst = SlideCompare.byHand(first, second);
			// Following the first with this puts the second where it is
			var again = SlideCompare.follow(first, SlideAlignment.inverse(toFirst));
			assertEquals(second.x(), again.x(), 1e-6);
			assertEquals(second.y(), again.y(), 1e-6);
			assertEquals(second.downsample(), again.downsample(), 1e-9);
			assertEquals(Math.sin(second.rotation()), Math.sin(again.rotation()), 1e-9);
			assertEquals(Math.cos(second.rotation()), Math.cos(again.rotation()), 1e-9);
		}
	}

	/**
	 * The exact places, measured at the middle of squares, put every point between them where it is, if the second
	 * slide is off from the fit by a little turn and shift (as a fit at a coarser scale leaves it); and back again.
	 */
	@Test
	void exactPlacesHoldBetweenTheSquares() {
		// The fit: the second slide on the first, turned and moved
		var fit = AffineTransform.getTranslateInstance(5000, -300);
		fit.rotate(0.6);
		var alignment = SlideAlignment.manual(fit);
		var toSecond = alignment.pieces.getFirst().toSecond();
		// Where the cells really are: a little off from the fit
		var off = AffineTransform.getTranslateInstance(3.2, -1.7);
		off.rotate(0.003, 20000, 20000);
		var truth = new AffineTransform(toSecond);
		truth.preConcatenate(off);
		var exact = new HashMap<Long, Point2D>();
		int cell = SlideCompare.CELL;
		for (int i = 70; i < 90; i++) {
			for (int j = 70; j < 90; j++) {
				// The shift on the first slide that the fit takes to where the cells really are
				var c = new Point2D.Double((i + 0.5) * cell, (j + 0.5) * cell);
				var there = SlideAlignment.inverse(toSecond).transform(truth.transform(c, null), null);
				exact.put(SlideCompare.key(i, j), new Point2D.Double(there.getX() - c.getX(), there.getY() - c.getY()));
			}
		}
		var random = new Random(3);
		for (int k = 0; k < 500; k++) {
			var p = new Point2D.Double((71 + random.nextDouble() * 18) * cell, (71 + random.nextDouble() * 18) * cell);
			var q = SlideCompare.firstToSecond(alignment, exact, p.getX(), p.getY(), key -> {}).transform(p, null);
			var want = truth.transform(p, null);
			assertEquals(want.getX(), q.getX(), 1e-6);
			assertEquals(want.getY(), q.getY(), 1e-6);
			var back = SlideCompare.secondToFirst(alignment, exact, q.getX(), q.getY(), key -> {}).transform(q, null);
			assertEquals(0, back.distance(p), 1e-3);
		}
	}

	@Test
	void wideSlidesGoOneAboveTheOther() {
		var wide = new Rectangle2D.Double(0, 0, 120000, 23000);
		var tall = new Rectangle2D.Double(0, 0, 23000, 120000);
		var square = new Rectangle2D.Double(0, 0, 50000, 50000);
		// A window wider than tall, as most are
		assertTrue(SlideCompare.stackedFits(1600, 900, wide, wide));
		assertFalse(SlideCompare.stackedFits(1600, 900, tall, tall));
		assertFalse(SlideCompare.stackedFits(1600, 900, square, square));
		assertTrue(SlideCompare.stackedFits(900, 1600, square, square));
	}

	/** A piece's fit by the stain is used only if the stain fits and the slide isn't stretched by it. */
	@Test
	void stainFitsThatWanderAreNotUsed() {
		var outline = AffineTransform.getRotateInstance(2.0);
		outline.translate(1000, -400);
		var near = new AffineTransform(outline);
		near.preConcatenate(AffineTransform.getTranslateInstance(12, -7));
		near.rotate(0.01);
		assertTrue(SlideAlignment.trusted(near, outline, 0.4));
		// Other tissue: the stain hardly fits
		assertFalse(SlideAlignment.trusted(near, outline, 0.03));
		assertFalse(SlideAlignment.trusted(near, outline, Double.NaN));
		// Squeezed by a fifth, as a free (affine) fit to other tissue can be
		var squeezed = new AffineTransform(outline);
		squeezed.scale(0.8, 0.8);
		assertFalse(SlideAlignment.trusted(squeezed, outline, 0.9));
		var stretched = new AffineTransform(outline);
		stretched.scale(1, 1.1);
		assertFalse(SlideAlignment.trusted(stretched, outline, 0.9));
	}
}
