package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.awt.Rectangle;
import java.util.Arrays;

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
	/** Sums of the smoothed channels and of their squares above and left of each pixel: [channel][y * (w + 1) + x]. */
	private final double[][] sums = new double[3][];
	private final double[][] squareSums = new double[3][];
	private final boolean[] first;
	private final boolean[] second;
	private final int[] queue;

	Wand(BufferedImage raw) {
		w = raw.getWidth();
		h = raw.getHeight();
		first = new boolean[w * h];
		second = new boolean[w * h];
		queue = new int[w * h];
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
			sums[c] = new double[(w + 1) * (h + 1)];
			squareSums[c] = new double[(w + 1) * (h + 1)];
			for (int y = 0; y < h; y++) {
				double sum = 0;
				double squares = 0;
				for (int x = 0; x < w; x++) {
					double v = smooth[c][y * w + x];
					sum += v;
					squares += v * v;
					int at = (y + 1) * (w + 1) + x + 1;
					sums[c][at] = sums[c][at - w - 1] + sum;
					squareSums[c][at] = squareSums[c][at - w - 1] + squares;
				}
			}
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
	 * @return the part of the mask that changed, or null if none did
	 */
	Rectangle select(double cx, double cy, double radius, BufferedImage mask, int value) {
		int seedX = (int)cx;
		int seedY = (int)cy;
		if (cx < 0 || cy < 0 || seedX >= w || seedY >= h)
			return null;
		int left = (int)Math.max(0, cx - radius);
		int top = (int)Math.max(0, cy - radius);
		int right = (int)Math.min(w - 1, cx + radius);
		int bottom = (int)Math.min(h - 1, cy + radius);

		int seed = seedY * w + seedX;
		var tolerance = new double[3];
		for (int c = 0; c < 3; c++) {
			double sum = total(sums[c], left, top, right, bottom);
			double squares = total(squareSums[c], left, top, right, bottom);
			int n = (right - left + 1) * (bottom - top + 1);
			double sd = Math.sqrt(Math.max(0, squares / n - sum / n * (sum / n)));
			tolerance[c] = Math.max(MIN_TOLERANCE, sd / SENSITIVITY);
		}

		// Kept from step to step: a drag selects many times
		var selected = first;
		clear(selected, left, top, right, bottom);
		selected[seed] = true;
		queue[0] = seed;
		double reach = radius * radius;
		int end = 1;
		int minX = seedX;
		int maxX = seedX;
		int minY = seedY;
		int maxY = seedY;
		for (int i = 0; i < end; i++) {
			int at = queue[i];
			int x = at % w;
			int y = at / w;
			int[] next = {x > left ? at - 1 : -1, x < right ? at + 1 : -1, y > top ? at - w : -1,
					y < bottom ? at + w : -1};
			for (int n : next) {
				if (n < 0 || selected[n])
					continue;
				double dx = n % w - cx;
				double dy = n / w - cy;
				if (dx * dx + dy * dy > reach || !alike(n, seed, tolerance))
					continue;
				selected[n] = true;
				queue[end++] = n;
				minX = Math.min(minX, n % w);
				maxX = Math.max(maxX, n % w);
				minY = Math.min(minY, n / w);
				maxY = Math.max(maxY, n / w);
			}
		}
		// Closing gaps can't add anything further from the selection than it grows by
		int fromX = Math.max(left, minX - CLOSE);
		int toX = Math.min(right, maxX + CLOSE);
		int fromY = Math.max(top, minY - CLOSE);
		int toY = Math.min(bottom, maxY + CLOSE);
		clear(second, left, top, right, bottom);
		grow(selected, second, left, top, right, bottom, fromX, fromY, toX, toY, true);
		grow(second, selected, left, top, right, bottom, fromX, fromY, toX, toY, false);

		var raster = mask.getRaster();
		int mw = mask.getWidth();
		int mh = mask.getHeight();
		int x0 = fromX * mw / w;
		int y0 = fromY * mh / h;
		int x1 = Math.min(mw, ((toX + 1) * mw + w - 1) / w);
		int y1 = Math.min(mh, ((toY + 1) * mh + h - 1) / h);
		// Only what changes is drawn again, and a drag mostly goes over what it has selected already
		int changedLeft = mw;
		int changedTop = mh;
		int changedRight = -1;
		int changedBottom = -1;
		for (int y = y0; y < y1; y++) {
			int row = (int)((y + 0.5) * h / mh);
			if (row < fromY || row > toY)
				continue;
			for (int x = x0; x < x1; x++) {
				int col = (int)((x + 0.5) * w / mw);
				if (col >= fromX && col <= toX && selected[row * w + col] && raster.getSample(x, y, 0) != value) {
					raster.setSample(x, y, 0, value);
					changedLeft = Math.min(changedLeft, x);
					changedTop = Math.min(changedTop, y);
					changedRight = Math.max(changedRight, x);
					changedBottom = Math.max(changedBottom, y);
				}
			}
		}
		if (changedRight < 0)
			return null;
		return new Rectangle(changedLeft, changedTop, changedRight - changedLeft + 1, changedBottom - changedTop + 1);
	}

	private void clear(boolean[] area, int left, int top, int right, int bottom) {
		for (int y = top; y <= bottom; y++)
			Arrays.fill(area, y * w + left, y * w + right + 1, false);
	}

	private double total(double[] table, int left, int top, int right, int bottom) {
		int n = w + 1;
		return table[(bottom + 1) * n + right + 1] - table[top * n + right + 1] - table[(bottom + 1) * n + left]
				+ table[top * n + left];
	}

	private boolean alike(int a, int b, double[] tolerance) {
		for (int c = 0; c < 3; c++) {
			if (Math.abs(smooth[c][a] - smooth[c][b]) > tolerance[c])
				return false;
		}
		return true;
	}

	/** Grow the selection by {@link #CLOSE} pixels within a box, or shrink it. Growing then shrinking closes gaps. */
	private void grow(boolean[] selected, boolean[] out, int left, int top, int right, int bottom, int fromX, int fromY,
			int toX, int toY, boolean grow) {
		for (int y = fromY; y <= toY; y++) {
			for (int x = fromX; x <= toX; x++) {
				boolean result = !grow;
				int at = y * w + x;
				if (selected[at] == grow) {
					out[at] = grow;
					continue;
				}
				for (int dy = Math.max(-CLOSE, top - y); dy <= Math.min(CLOSE, bottom - y) && result != grow; dy++) {
					for (int dx = Math.max(-CLOSE, left - x); dx <= Math.min(CLOSE, right - x) && result != grow; dx++) {
						if (dx * dx + dy * dy <= CLOSE * CLOSE + 1 && selected[(y + dy) * w + x + dx] == grow)
							result = grow;
					}
				}
				out[y * w + x] = result;
			}
		}
	}

}
