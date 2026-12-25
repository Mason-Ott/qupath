package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import qupath.lib.images.servers.ImageServer;
import qupath.lib.regions.RegionRequest;

/**
 * A small description of the tissue of a slide that stays about the same when the glass is scanned again, turned or
 * mirrored: the size of each piece, and how its darkness is spread around its middle. Comparing two takes no time, so
 * every slide can be compared with every other.
 *
 * @param pieces the largest pieces of tissue, largest first
 */
record SlidePrint(List<Piece> pieces) {

	/** µm per pixel of the picture that is described. */
	private static final double UM = 16;
	/** Distance in pixels within which tissue is one piece. */
	private static final int JOIN = 3;
	private static final int MOST_PIECES = 8;
	private static final double LEAST_SHARE = 0.03;
	private static final int RINGS = 8, ANGLES = 64, WAVES = 8;

	/**
	 * @param area in mm²
	 * @param pattern for rings around the middle, how strong each number of waves around the ring is, which turning or
	 * mirroring the piece doesn't change
	 */
	record Piece(double area, double[] pattern) {}

	static SlidePrint of(ImageServer<BufferedImage> server) throws IOException {
		double mpp = server.getPixelCalibration().getAveragedPixelSizeMicrons();
		if (!(mpp > 0))
			mpp = 0.25;
		var image = server.readRegion(RegionRequest.createInstance(server.getPath(), UM / mpp, 0, 0,
				server.getWidth(), server.getHeight()));
		return of(image);
	}

	/** @param image a picture of a slide at about {@value #UM} µm per pixel */
	static SlidePrint of(BufferedImage image) {
		int w = image.getWidth(), h = image.getHeight();
		var rgb = image.getRGB(0, 0, w, h, null, 0, w);
		var dark = new float[w * h];
		var near = new boolean[w * h];
		var tissue = new boolean[w * h];
		for (int i = 0; i < rgb.length; i++) {
			int r = rgb[i] >> 16 & 0xff, g = rgb[i] >> 8 & 0xff, b = rgb[i] & 0xff;
			int max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
			// Coloured and not black: neither glass nor the black around a scan
			if (max - min > 18 && max > 60) {
				tissue[i] = true;
				dark[i] = 1 - (r + g + b) / 765f;
				for (int y = Math.max(0, i / w - JOIN); y <= Math.min(h - 1, i / w + JOIN); y++)
					Arrays.fill(near, y * w + Math.max(0, i % w - JOIN), y * w + Math.min(w - 1, i % w + JOIN) + 1, true);
			}
		}

		var label = new int[w * h];
		var stack = new int[w * h];
		var found = new ArrayList<double[]>();	// label, pixels of tissue, sum of x, sum of y
		long total = 0;
		for (int start = 0; start < near.length; start++) {
			if (!near[start] || label[start] != 0)
				continue;
			int id = found.size() + 1;
			var sums = new double[] {id, 0, 0, 0};
			int n = 0;
			stack[n++] = start;
			label[start] = id;
			while (n > 0) {
				int p = stack[--n];
				int x = p % w, y = p / w;
				if (tissue[p]) {
					sums[1]++;
					sums[2] += x;
					sums[3] += y;
				}
				for (int q : new int[] {x > 0 ? p - 1 : -1, x < w - 1 ? p + 1 : -1, p - w, p + w}) {
					if (q >= 0 && q < near.length && near[q] && label[q] == 0) {
						label[q] = id;
						stack[n++] = q;
					}
				}
			}
			total += (long)sums[1];
			found.add(sums);
		}
		found.sort(Comparator.comparingDouble(s -> -s[1]));

		var pieces = new ArrayList<Piece>();
		for (var sums : found) {
			if (pieces.size() == MOST_PIECES || sums[1] < LEAST_SHARE * total || sums[1] < 50)
				break;
			pieces.add(new Piece(sums[1] * UM * UM / 1e6,
					pattern(dark, label, (int)sums[0], w, h, sums[2] / sums[1], sums[3] / sums[1], sums[1])));
		}
		return new SlidePrint(List.copyOf(pieces));
	}

	private static double[] pattern(float[] dark, int[] label, int id, int w, int h, double cx, double cy, double pixels) {
		// The radius of a disc with as much tissue
		double radius = Math.sqrt(pixels / Math.PI);
		var pattern = new double[RINGS * WAVES];
		var ring = new double[ANGLES];
		for (int k = 0; k < RINGS; k++) {
			double r = radius * 1.8 * (k + 0.5) / RINGS;
			for (int a = 0; a < ANGLES; a++) {
				// The mean of a few places across the ring, so that a small shift changes little
				double sum = 0;
				for (int s = 0; s < 4; s++) {
					double at = r + radius * 1.8 / RINGS * (s / 4.0 - 0.375);
					int x = (int)Math.round(cx + at * Math.cos(2 * Math.PI * a / ANGLES));
					int y = (int)Math.round(cy + at * Math.sin(2 * Math.PI * a / ANGLES));
					if (x >= 0 && y >= 0 && x < w && y < h && label[y * w + x] == id)
						sum += dark[y * w + x];
				}
				ring[a] = sum / 4;
			}
			for (int wave = 0; wave < WAVES; wave++) {
				double re = 0, im = 0;
				for (int a = 0; a < ANGLES; a++) {
					re += ring[a] * Math.cos(2 * Math.PI * wave * a / ANGLES);
					im += ring[a] * Math.sin(2 * Math.PI * wave * a / ANGLES);
				}
				pattern[k * WAVES + wave] = Math.hypot(re, im) / ANGLES;
			}
		}
		return pattern;
	}

	/** How unlike two slides look: 0 for the same picture, more the more they differ. */
	double distance(SlidePrint other) {
		if (pieces.isEmpty() || other.pieces.isEmpty())
			return Double.POSITIVE_INFINITY;
		var fewer = pieces.size() <= other.pieces.size() ? this : other;
		var more = fewer == this ? other : this;
		var used = new boolean[more.pieces.size()];
		double cost = 0, area = 0;
		for (var piece : fewer.pieces) {
			double best = Double.MAX_VALUE;
			int at = -1;
			for (int i = 0; i < more.pieces.size(); i++) {
				double d = used[i] ? Double.MAX_VALUE : distance(piece, more.pieces.get(i));
				if (d < best) {
					best = d;
					at = i;
				}
			}
			used[at] = true;
			cost += piece.area * best;
			area += piece.area;
		}
		// Pieces the other slide doesn't have count against them, but less: a scan can leave a piece out
		double left = 0, all = 0;
		for (int i = 0; i < used.length; i++) {
			all += more.pieces.get(i).area;
			if (!used[i])
				left += more.pieces.get(i).area;
		}
		return cost / area + 0.5 * left / all;
	}

	private static double distance(Piece a, Piece b) {
		double differ = 0, size = 0;
		for (int i = 0; i < a.pattern.length; i++) {
			differ += Math.abs(a.pattern[i] - b.pattern[i]);
			size += a.pattern[i] + b.pattern[i];
		}
		return Math.abs(Math.log(a.area / b.area)) + (size == 0 ? 0 : 2 * differ / size);
	}

}
