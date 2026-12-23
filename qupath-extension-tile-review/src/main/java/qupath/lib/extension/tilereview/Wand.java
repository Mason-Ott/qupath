package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.util.ArrayDeque;

/**
 * Selects what looks alike around a point, in the way of QuPath's own wand tool (which only draws annotations in
 * a viewer): the image is smoothed, and the selection grows from the point over pixels of a similar colour. How
 * similar depends on how much the colours around the point vary, and it never grows out of a circle.
 */
class Wand {

	// Defaults of QuPath's wand: a patch of 149 pixels, smoothing of 4 pixels (both on the screen), sensitivity 2
	/** On the screen, where the tile is about a third larger than its image. */
	static final double RADIUS = 149 / 2.0;
	private static final double SIGMA = 3;
	private static final double SENSITIVITY = 2;
	/** Lowest tolerance per channel, or noise would leave holes in an even area such as solid ink. */
	private static final double MIN_TOLERANCE = 6;
	/** Gaps up to about this many pixels are closed. */
	private static final int CLOSE = 2;

	private final int w;
	private final int h;
	/** Smoothed channels: [channel][y * w + x]. */
	private final float[][] smooth = new float[3][];

	Wand(BufferedImage raw) {
		w = raw.getWidth();
		h = raw.getHeight();
		var kernel = new float[2 * (int)Math.ceil(2 * SIGMA) + 1];
		int half = kernel.length / 2;
		for (int i = 0; i < kernel.length; i++)
			kernel[i] = (float)Math.exp(-(i - half) * (i - half) / (2 * SIGMA * SIGMA));
		int[] rgb = raw.getRGB(0, 0, w, h, null, 0, w);
		for (int c = 0; c < 3; c++) {
			var values = new float[w * h];
			for (int i = 0; i < values.length; i++)
				values[i] = rgb[i] >> 8 * c & 0xFF;
			smooth[c] = blur(blur(values, kernel, 1), kernel, w);
		}
	}

	/** Smooth along rows (step 1) or columns (step w). Outside the image doesn't count. */
	private float[] blur(float[] values, float[] kernel, int step) {
		int half = kernel.length / 2;
		var out = new float[values.length];
		for (int y = 0; y < h; y++) {
			for (int x = 0; x < w; x++) {
				int at = step == 1 ? x : y;
				int end = step == 1 ? w : h;
				float sum = 0;
				float weight = 0;
				for (int k = Math.max(-half, -at); k <= Math.min(half, end - 1 - at); k++) {
					sum += kernel[k + half] * values[y * w + x + k * step];
					weight += kernel[k + half];
				}
				out[y * w + x] = sum / weight;
			}
		}
		return out;
	}

	/**
	 * Set the selection around a point in a mask, which may have another size than the image.
	 *
	 * @param cx position in the image
	 * @param cy position in the image
	 * @param radius how far the selection can reach, in pixels of the image
	 */
	void select(double cx, double cy, double radius, BufferedImage mask, int value) {
		int seedX = (int)cx;
		int seedY = (int)cy;
		if (cx < 0 || cy < 0 || seedX >= w || seedY >= h)
			return;
		int left = (int)Math.max(0, cx - radius);
		int top = (int)Math.max(0, cy - radius);
		int right = (int)Math.min(w - 1, cx + radius);
		int bottom = (int)Math.min(h - 1, cy + radius);

		int seed = seedY * w + seedX;
		var tolerance = new double[3];
		for (int c = 0; c < 3; c++) {
			double sum = 0;
			double squares = 0;
			for (int y = top; y <= bottom; y++) {
				for (int x = left; x <= right; x++) {
					double v = smooth[c][y * w + x];
					sum += v;
					squares += v * v;
				}
			}
			int n = (right - left + 1) * (bottom - top + 1);
			double sd = Math.sqrt(Math.max(0, squares / n - sum / n * (sum / n)));
			tolerance[c] = Math.max(MIN_TOLERANCE, sd / SENSITIVITY);
		}

		var selected = new boolean[w * h];
		var queue = new ArrayDeque<Integer>();
		selected[seed] = true;
		queue.add(seed);
		while (!queue.isEmpty()) {
			int at = queue.remove();
			int x = at % w;
			int y = at / w;
			int[] next = {x > left ? at - 1 : -1, x < right ? at + 1 : -1, y > top ? at - w : -1,
					y < bottom ? at + w : -1};
			for (int n : next) {
				if (n < 0 || selected[n] || Math.hypot(n % w - cx, n / w - cy) > radius || !alike(n, seed, tolerance))
					continue;
				selected[n] = true;
				queue.add(n);
			}
		}
		selected = grow(grow(selected, left, top, right, bottom, true), left, top, right, bottom, false);

		var raster = mask.getRaster();
		for (int y = 0; y < mask.getHeight(); y++) {
			int fromY = (int)((y + 0.5) * h / mask.getHeight());
			if (fromY < top || fromY > bottom)
				continue;
			for (int x = 0; x < mask.getWidth(); x++) {
				if (selected[fromY * w + (int)((x + 0.5) * w / mask.getWidth())])
					raster.setSample(x, y, 0, value);
			}
		}
	}

	private boolean alike(int a, int b, double[] tolerance) {
		for (int c = 0; c < 3; c++) {
			if (Math.abs(smooth[c][a] - smooth[c][b]) > tolerance[c])
				return false;
		}
		return true;
	}

	/** Grow the selection by {@link #CLOSE} pixels within a box, or shrink it. Growing then shrinking closes gaps. */
	private boolean[] grow(boolean[] selected, int left, int top, int right, int bottom, boolean grow) {
		var out = new boolean[selected.length];
		for (int y = top; y <= bottom; y++) {
			for (int x = left; x <= right; x++) {
				boolean result = !grow;
				for (int dy = Math.max(-CLOSE, top - y); dy <= Math.min(CLOSE, bottom - y) && result != grow; dy++) {
					for (int dx = Math.max(-CLOSE, left - x); dx <= Math.min(CLOSE, right - x) && result != grow; dx++) {
						if (dx * dx + dy * dy <= CLOSE * CLOSE + 1 && selected[(y + dy) * w + x + dx] == grow)
							result = grow;
					}
				}
				out[y * w + x] = result;
			}
		}
		return out;
	}

}
