package qupath.lib.extension.tilereview;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.awt.geom.AffineTransform;
import java.awt.geom.Point2D;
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
}
