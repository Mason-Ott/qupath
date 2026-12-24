package qupath.lib.extension.tilereview;

import static org.bytedeco.opencv.global.opencv_core.BORDER_CONSTANT;
import static org.bytedeco.opencv.global.opencv_core.CV_32F;
import static org.bytedeco.opencv.global.opencv_core.CV_32S;
import static org.bytedeco.opencv.global.opencv_core.CV_8U;
import static org.bytedeco.opencv.global.opencv_core.copyMakeBorder;
import static org.bytedeco.opencv.global.opencv_core.minMaxLoc;
import static org.bytedeco.opencv.global.opencv_core.subtract;
import static org.bytedeco.opencv.global.opencv_imgproc.GaussianBlur;
import static org.bytedeco.opencv.global.opencv_imgproc.INTER_LINEAR;
import static org.bytedeco.opencv.global.opencv_imgproc.MORPH_ELLIPSE;
import static org.bytedeco.opencv.global.opencv_imgproc.TM_CCOEFF_NORMED;
import static org.bytedeco.opencv.global.opencv_imgproc.WARP_INVERSE_MAP;
import static org.bytedeco.opencv.global.opencv_imgproc.connectedComponentsWithStats;
import static org.bytedeco.opencv.global.opencv_imgproc.dilate;
import static org.bytedeco.opencv.global.opencv_imgproc.getStructuringElement;
import static org.bytedeco.opencv.global.opencv_imgproc.matchTemplate;
import static org.bytedeco.opencv.global.opencv_imgproc.warpAffine;
import static org.bytedeco.opencv.global.opencv_video.MOTION_AFFINE;
import static org.bytedeco.opencv.global.opencv_video.MOTION_EUCLIDEAN;
import static org.bytedeco.opencv.global.opencv_video.MOTION_TRANSLATION;
import static org.bytedeco.opencv.global.opencv_video.findTransformECC;

import java.awt.Rectangle;
import java.awt.geom.AffineTransform;
import java.awt.geom.NoninvertibleTransformException;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import org.bytedeco.javacpp.DoublePointer;
import org.bytedeco.javacpp.indexer.IntIndexer;
import org.bytedeco.javacpp.indexer.UByteIndexer;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Point;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;
import org.bytedeco.opencv.opencv_core.TermCriteria;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import qupath.lib.images.servers.ImageServer;
import qupath.lib.regions.RegionRequest;
import qupath.opencv.tools.OpenCVTools;

/**
 * Where the tissue of one slide lies on another. Found first from the outline of the tissue, at every rotation and
 * mirrored, then from the stain, piece of tissue by piece, since the pieces on a slide are laid down one by one.
 * <p>
 * Coordinates are full-resolution pixels. Of the two slides, the pieces are those of the one with less tissue (the
 * "source"), which lies somewhere on the other.
 */
class SlideAlignment {

	private static final Logger logger = LoggerFactory.getLogger(SlideAlignment.class);

	/** Pixel size assumed for a slide that doesn't say. */
	private static final double DEFAULT_MPP = 0.25;
	/** µm per pixel where the outlines are compared at every rotation. */
	private static final double COARSE_UM = 32;
	/** µm per pixel of the first and the finer fit of each piece. */
	private static final double PIECE_UM = 8;
	private static final double FINE_UM = 4;
	/** Largest side of a piece's picture in the finer fit; larger pieces are fitted at a coarser scale. */
	private static final int FINE_MAX_PX = 3000;
	/** Tissue closer than this is one piece. */
	private static final double JOIN_UM = 40;
	/** Pieces with less than this share of the tissue are left out. */
	private static final double LEAST_PIECE = 0.05;
	private static final int MAX_PIECES = 12;
	/** How much better the outlines must fit mirrored for the slides to be taken as mirrored. */
	private static final double MIRROR_MARGIN = 0.1;
	/**
	 * A piece's fit by the stain is kept only if the stain is at least this alike once fitted (other sections of the
	 * same tissue give about 0.3 to 0.5, other tissue a few hundredths) and the slide isn't stretched by it.
	 */
	private static final double LEAST_FIT = 0.15;
	private static final double MOST_STRETCH = 0.05;
	/** µm of glass around a piece in its finer fit. */
	private static final double MARGIN_UM = 250;

	/** Scales of {@link #check}, µm per pixel, and the size of its pictures. */
	static final double[] CHECK_UM = {4, 1, 0.25};
	private static final int CHECK_TEMPLATE = 240;
	private static final int CHECK_SEARCH = 480;

	/**
	 * One piece of tissue that lies on both slides.
	 *
	 * @param first where it is on the first slide
	 * @param second where it is on the second slide
	 * @param toFirst from the second slide's pixels to the first's
	 * @param match how alike the stain is once lined up (correlation, up to 1), or NaN if only the outline was used
	 */
	record Piece(Rectangle2D first, Rectangle2D second, AffineTransform toFirst, double match) {

		AffineTransform toSecond() {
			return inverse(toFirst);
		}

		Piece with(AffineTransform toFirst) {
			return new Piece(toFirst.createTransformedShape(second).getBounds2D(), second, toFirst, match);
		}
	}

	/** How alike the two slides are around one place, at each of {@link #CHECK_UM}. */
	record Check(double[] match, double tissue) {}

	final List<Piece> pieces;
	/** How alike the outlines of the tissue are, at {@link #COARSE_UM}; NaN if lined up by hand. */
	final double outlineMatch;
	final boolean mirrored;
	/** The second slide's tissue lies on the first slide (true), or the other way round. */
	final boolean secondOnFirst;
	/** Where the smaller tissue lies on the other slide's tissue, as a share of its width and height. */
	final double whereX, whereY;
	/** The smaller slide's tissue over the larger's, by area; NaN if lined up by hand. */
	final double tissueRatio;
	/** Tissue of each slide, and the part of the smaller one's that was lined up, in mm²; NaN if lined up by hand. */
	final double tissueFirst, tissueSecond, tissueShared;
	final List<String> warnings;
	/** The two slides hold the same image, pixel for pixel: one file is a copy of the other. */
	final boolean identical;

	private SlideAlignment(List<Piece> pieces, double outlineMatch, boolean mirrored, boolean secondOnFirst,
			double whereX, double whereY, double tissueRatio, double[] tissue, List<String> warnings, boolean identical) {
		this.pieces = List.copyOf(pieces);
		this.outlineMatch = outlineMatch;
		this.mirrored = mirrored;
		this.secondOnFirst = secondOnFirst;
		this.whereX = whereX;
		this.whereY = whereY;
		this.tissueRatio = tissueRatio;
		this.tissueFirst = tissue[0];
		this.tissueSecond = tissue[1];
		this.tissueShared = tissue[2];
		this.warnings = List.copyOf(warnings);
		this.identical = identical;
	}

	/** Slides the user lined up by hand: the same transform everywhere. */
	static SlideAlignment manual(AffineTransform secondToFirst) {
		var everywhere = new Rectangle2D.Double(-1e9, -1e9, 2e9, 2e9);
		var piece = new Piece(everywhere, everywhere, secondToFirst, Double.NaN);
		return new SlideAlignment(List.of(piece), Double.NaN, secondToFirst.getDeterminant() < 0, true,
				Double.NaN, Double.NaN, Double.NaN, new double[] {Double.NaN, Double.NaN, Double.NaN}, List.of(), false);
	}

	/** The same, with one piece lined up differently. */
	SlideAlignment replace(Piece old, AffineTransform secondToFirst) {
		var list = new ArrayList<>(pieces);
		list.set(list.indexOf(old), old.with(secondToFirst));
		return new SlideAlignment(list, outlineMatch, mirrored, secondOnFirst, whereX, whereY, tissueRatio,
				new double[] {tissueFirst, tissueSecond, tissueShared}, warnings, false);
	}

	/** The piece at a point of the first slide, or the nearest one. */
	Piece pieceOnFirst(double x, double y) {
		return pieces.stream().min(Comparator.comparingDouble(p -> distance(p.first(), x, y))).orElseThrow();
	}

	/** The piece at a point of the second slide, or the nearest one. */
	Piece pieceOnSecond(double x, double y) {
		return pieces.stream().min(Comparator.comparingDouble(p -> distance(p.second(), x, y))).orElseThrow();
	}

	/** Whether a point of the first slide is on tissue found on both slides. */
	boolean onBoth(double x, double y) {
		return distance(pieceOnFirst(x, y).first(), x, y) == 0;
	}

	static double distance(Rectangle2D r, double x, double y) {
		double dx = Math.max(0, Math.max(r.getMinX() - x, x - r.getMaxX()));
		double dy = Math.max(0, Math.max(r.getMinY() - y, y - r.getMaxY()));
		return Math.hypot(dx, dy);
	}

	/** Mean match of the pieces' stain, weighted by their size; NaN if none was measured. */
	double match() {
		double sum = 0, weight = 0;
		for (var piece : pieces) {
			if (Double.isNaN(piece.match()))
				continue;
			double w = piece.second().getWidth() * piece.second().getHeight();
			sum += w * piece.match();
			weight += w;
		}
		return weight == 0 ? Double.NaN : sum / weight;
	}

	/** Rotation of the second slide's tissue onto the first's, in degrees, of the largest piece. */
	double rotation() {
		var t = pieces.getFirst().toFirst();
		return Math.toDegrees(Math.atan2(t.getShearY(), t.getScaleX()));
	}

	/**
	 * Find where the tissue of one slide lies on the other.
	 *
	 * @param cancelled checked now and then: if it says true, this stops with an {@link InterruptedIOException}
	 * @param progress gets a short text now and then
	 * @throws IOException if a slide can't be read, or the tissue doesn't line up at all
	 */
	static SlideAlignment find(ImageServer<BufferedImage> first, ImageServer<BufferedImage> second,
			BooleanSupplier cancelled, Consumer<String> progress) throws IOException {
		var warnings = new ArrayList<String>();
		var a = new Slide(first, warnings);
		var b = new Slide(second, warnings);

		progress.accept("Reading the slides");
		var a32 = a.read(COARSE_UM, null);
		var b32 = b.read(COARSE_UM, null);
		stopIf(cancelled);
		long tissueA = a32.tissueCount(), tissueB = b32.tissueCount();
		if (Math.min(tissueA, tissueB) < 20)
			throw new IOException("One of the slides has almost no tissue that could be found.");
		// The slide with less tissue is found on the other
		boolean secondOnFirst = tissueB <= tissueA;
		var source = secondOnFirst ? b : a;
		var target = secondOnFirst ? a : b;
		var s32 = secondOnFirst ? b32 : a32;
		var t32 = secondOnFirst ? a32 : b32;

		progress.accept("Comparing the outlines of the tissue at every rotation");
		var every = IntStream.range(0, 120).mapToDouble(i -> i * 3.0).toArray();
		var turned = new Pose[2];
		for (int m = 0; m < 2; m++) {
			var coarse = sweep(s32, t32, every, new boolean[] {m == 1}, cancelled);
			turned[m] = sweep(s32, t32, IntStream.rangeClosed(-12, 12).mapToDouble(i -> coarse.angle + i * 0.25).toArray(),
					new boolean[] {m == 1}, cancelled);
		}
		logger.info("Outlines: match {} at {} degrees; mirrored {} at {} degrees", turned[0].score, turned[0].angle,
				turned[1].score, turned[1].angle);
		// A section is seldom mirrored (only if it turns over before it is mounted), while the outlines of other
		// tissue can fit a little better mirrored by chance: mirrored only if clearly better
		var fine = turned[1].score > turned[0].score + MIRROR_MARGIN ? turned[1] : turned[0];
		if (fine.score < 0.3)
			throw new IOException(String.format("The outlines of the tissue don't line up (best match %.2f).", fine.score));
		// Source full resolution -> target full resolution
		var global = concat(t32.toFull(), fine.transform, s32.toPicture());

		progress.accept("Reading the slides in more detail");
		var s8 = source.read(PIECE_UM, null);
		var t8 = target.read(PIECE_UM, null);
		stopIf(cancelled);
		var where = global.transform(s8.toFull().transform(s8.tissueCentre(), null), null);
		var whereOnTarget = t8.toPicture().transform(where, null);
		var targetBox = t8.tissueBounds();

		int motion = fine.mirrored ? MOTION_AFFINE : MOTION_EUCLIDEAN;
		var pieces = new ArrayList<Piece>();
		var found = s8.pieces((int)Math.round(JOIN_UM / PIECE_UM));
		for (int i = 0; i < found.size(); i++) {
			stopIf(cancelled);
			progress.accept("Lining up piece " + (i + 1) + " of " + found.size());
			var piece = found.get(i);
			var transform = global;
			double match = Double.NaN;
			boolean fitted = false;
			// The pieces' first fit, on the whole slides
			try (var mask = s8.mask(piece)) {
				var warp = concat(s8.toPicture(), inverse(transform), t8.toFull());
				double cc = ecc(t8, s8, warp, mask, motion);
				var fit = concat(t8.toFull(), inverse(warp), s8.toPicture());
				match = cc;
				if (trusted(fit, global, cc)) {
					transform = fit;
					fitted = true;
				} else {
					logger.info("Piece {}: the stain doesn't fit (match {}): placed by the outline", i + 1, cc);
				}
			} catch (RuntimeException e) {
				logger.info("Piece {} could not be fitted at {} µm: {}", i + 1, PIECE_UM, e.getMessage());
			}
			// Finer, on the piece and what lies around it
			if (fitted) {
				try {
					var boxS = s8.toFull().createTransformedShape(piece.bounds()).getBounds2D();
					double um = Math.max(FINE_UM, Math.max(boxS.getWidth(), boxS.getHeight()) * source.mpp / FINE_MAX_PX);
					var sc = source.read(um, grow(boxS, MARGIN_UM / source.mpp));
					var boxT = transform.createTransformedShape(sc.fullBounds()).getBounds2D();
					var tc = target.read(um, grow(boxT, MARGIN_UM / target.mpp));
					try (var mask = sc.maskWithin(piece, s8)) {
						var warp = concat(sc.toPicture(), inverse(transform), tc.toFull());
						double cc = ecc(tc, sc, warp, mask, motion);
						var fit = concat(tc.toFull(), inverse(warp), sc.toPicture());
						if (trusted(fit, global, cc)) {
							transform = fit;
							match = cc;
						}
					}
				} catch (RuntimeException e) {
					logger.info("Piece {} could not be fitted at {} µm: {}", i + 1, FINE_UM, e.getMessage());
				}
			}
			var boxSource = s8.toFull().createTransformedShape(piece.bounds()).getBounds2D();
			var boxTarget = transform.createTransformedShape(boxSource).getBounds2D();
			pieces.add(secondOnFirst
					? new Piece(boxTarget, boxSource, transform, match)
					: new Piece(boxSource, boxTarget, inverse(transform), match));
		}
		if (pieces.isEmpty())
			throw new IOException("No piece of tissue was large enough to line up.");
		// A copy of the same file: then the slides line up exactly, without a shift, which the fits come near only
		progress.accept("Checking whether the slides are copies of one file");
		boolean identical = identical(first, second, secondOnFirst ? t8 : s8);
		if (identical) {
			logger.info("The slides hold the same image, pixel for pixel");
			pieces.replaceAll(p -> new Piece(p.first(), p.first(), new AffineTransform(), 1));
		}
		return new SlideAlignment(pieces, fine.score, fine.mirrored, secondOnFirst,
				(whereOnTarget.getX() - targetBox.getX()) / targetBox.getWidth(),
				(whereOnTarget.getY() - targetBox.getY()) / targetBox.getHeight(),
				Math.min(tissueA, tissueB) / (double)Math.max(tissueA, tissueB),
				new double[] {area(tissueA, COARSE_UM), area(tissueB, COARSE_UM), area(s8.tissueIn(found), PIECE_UM)},
				warnings, identical);
	}

	/** Side of the squares {@link #identical} compares, in full-resolution pixels. */
	private static final int SAME_PX = 256;

	/**
	 * Whether two slides hold the same image: the same size, and the same pixels in squares spread over the
	 * tissue (glass alone could be blank in two scans). Two scans of one slide are never the same pixel for pixel.
	 * @param onFirst the first slide's tissue, at a coarse scale
	 */
	static boolean identical(ImageServer<BufferedImage> first, ImageServer<BufferedImage> second, Picture onFirst)
			throws IOException {
		if (first.getWidth() != second.getWidth() || first.getHeight() != second.getHeight())
			return false;
		var tissue = new ArrayList<Integer>();
		for (int i = 0; i < onFirst.tissue.length; i++)
			if (onFirst.tissue[i] != 0)
				tissue.add(i);
		if (tissue.isEmpty())
			return false;
		int n = Math.min(12, tissue.size()), varied = 0;
		var toFull = onFirst.toFull();
		for (int k = 0; k < n; k++) {
			int i = tissue.get((int)((k + 0.5) * tissue.size() / n));
			var at = toFull.transform(new Point2D.Double(i % onFirst.width + 0.5, i / onFirst.width + 0.5), null);
			int x = (int)Math.clamp(at.getX() - SAME_PX / 2.0, 0, Math.max(0, first.getWidth() - SAME_PX));
			int y = (int)Math.clamp(at.getY() - SAME_PX / 2.0, 0, Math.max(0, first.getHeight() - SAME_PX));
			int w = Math.min(SAME_PX, first.getWidth()), h = Math.min(SAME_PX, first.getHeight());
			var a = first.readRegion(RegionRequest.createInstance(first.getPath(), 1, x, y, w, h)).getRGB(0, 0, w, h, null, 0, w);
			var b = second.readRegion(RegionRequest.createInstance(second.getPath(), 1, x, y, w, h)).getRGB(0, 0, w, h, null, 0, w);
			if (!java.util.Arrays.equals(a, b))
				return false;
			// Only squares with something in them count
			if (java.util.Arrays.stream(a).distinct().limit(50).count() >= 50)
				varied++;
		}
		return varied >= 3;
	}

	/**
	 * Compare the slides around a point of the first, at {@link #CHECK_UM}. At each scale the place on the second
	 * slide is moved to where it fits best, which the next, finer scale starts from.
	 */
	static Check check(ImageServer<BufferedImage> first, ImageServer<BufferedImage> second, Piece piece,
			double x, double y) throws IOException {
		var warnings = new ArrayList<String>();
		var a = new Slide(first, warnings);
		var b = new Slide(second, warnings);
		var toSecond = piece.toSecond();
		double scale = Math.sqrt(Math.abs(toSecond.getDeterminant()));
		// The second slide's directions, in the first's: no scale, as both are read at the same µm per pixel
		var turn = new AffineTransform(toSecond.getScaleX() / scale, toSecond.getShearY() / scale,
				toSecond.getShearX() / scale, toSecond.getScaleY() / scale, 0, 0);
		var at = toSecond.transform(new Point2D.Double(x, y), null);
		double[] match = new double[CHECK_UM.length];
		double tissue = 0;
		for (int i = 0; i < CHECK_UM.length; i++) {
			double um = CHECK_UM[i];
			var template = a.around(um, x, y, CHECK_TEMPLATE);
			if (i == CHECK_UM.length - 1)
				tissue = template.tissueShare();
			int big = (int)Math.ceil(CHECK_SEARCH * 1.5);
			var around = b.around(um, at.getX(), at.getY(), big);
			// Second slide's picture, turned into the first's directions
			var m = new AffineTransform(turn);
			var centre = turn.transform(new Point2D.Double(CHECK_SEARCH / 2.0, CHECK_SEARCH / 2.0), null);
			m.preConcatenate(AffineTransform.getTranslateInstance(big / 2.0 - centre.getX(), big / 2.0 - centre.getY()));
			try (var src = around.darkMat(); var turned = new Mat(); var tpl = template.darkMat();
					var result = new Mat(); var warp = toMat(m)) {
				warpAffine(src, turned, warp, new Size(CHECK_SEARCH, CHECK_SEARCH), INTER_LINEAR | WARP_INVERSE_MAP,
						BORDER_CONSTANT, new Scalar(0.0));
				// Finer than the structures: compare only the detail, so that the edge of a lumen or of the
				// tissue doesn't make different cells look alike
				if (um <= 1) {
					highPass(turned);
					highPass(tpl);
				}
				matchTemplate(turned, tpl, result, TM_CCOEFF_NORMED);
				var best = best(result);
				match[i] = best.score;
				double dx = best.x + CHECK_TEMPLATE / 2.0 - CHECK_SEARCH / 2.0;
				double dy = best.y + CHECK_TEMPLATE / 2.0 - CHECK_SEARCH / 2.0;
				// That far in the first slide's directions: move the place on the second slide by as much
				var step = turn.deltaTransform(new Point2D.Double(dx * um / b.mpp, dy * um / b.mpp), null);
				at = new Point2D.Double(at.getX() + step.getX(), at.getY() + step.getY());
			}
		}
		return new Check(match, tissue);
	}

	/** Side of the square, in full-resolution pixels, that {@link #exact} compares. */
	static final int EXACT_PX = 384;
	/** Furthest {@link #exact} looks, in full-resolution pixels, from where the piece puts a point. */
	private static final int EXACT_SEARCH = 48;
	/** Least correlation of the cells at full resolution for {@link #exact} to count: only the same cells. */
	private static final double EXACT_MATCH = 0.7;

	/**
	 * The exact place at a point of the first slide, at full resolution: how far (in the first slide's pixels) the
	 * same cells of the second slide are from where the piece puts them. The second slide's point is then
	 * {@code piece.toSecond()} of the point plus this. A piece is fitted at {@link #FINE_UM} µm per pixel and is off
	 * by a few full-resolution pixels; a second scan also stretches a little here and there.
	 *
	 * @return null where it can't be told: too little tissue, or not the same cells
	 */
	static Point2D exact(ImageServer<BufferedImage> first, ImageServer<BufferedImage> second, Piece piece,
			double x, double y) throws IOException {
		int x0 = (int)Math.round(x) - EXACT_PX / 2, y0 = (int)Math.round(y) - EXACT_PX / 2;
		if (x0 < 0 || y0 < 0 || x0 + EXACT_PX > first.getWidth() || y0 + EXACT_PX > first.getHeight())
			return null;
		var mine = new Picture(first.readRegion(RegionRequest.createInstance(first.getPath(), 1, x0, y0, EXACT_PX, EXACT_PX)),
				x0, y0, 1);
		if (mine.tissueShare() < 0.15)
			return null;
		var toSecond = piece.toSecond();
		var box = toSecond.createTransformedShape(new Rectangle(x0, y0, EXACT_PX, EXACT_PX)).getBounds();
		box.grow(EXACT_SEARCH + 2, EXACT_SEARCH + 2);
		var inside = box.intersection(new Rectangle(0, 0, second.getWidth(), second.getHeight()));
		if (inside.width < EXACT_PX || inside.height < EXACT_PX)
			return null;
		var theirs = new Picture(second.readRegion(RegionRequest.createInstance(second.getPath(), 1,
				inside.x, inside.y, inside.width, inside.height)), inside.x, inside.y, 1);
		// From a pixel of the bigger square around the first slide's (pixel centres) to a pixel of the second's picture
		int big = EXACT_PX + 2 * EXACT_SEARCH;
		var m = AffineTransform.getTranslateInstance(-inside.x - 0.5, -inside.y - 0.5);
		m.concatenate(toSecond);
		m.concatenate(AffineTransform.getTranslateInstance(x0 - EXACT_SEARCH + 0.5, y0 - EXACT_SEARCH + 0.5));
		try (var src = theirs.darkMat(); var turned = new Mat(); var tpl = mine.darkMat(); var result = new Mat();
				var warp = toMat(m)) {
			// The second slide's cells, turned and placed as the first's
			warpAffine(src, turned, warp, new Size(big, big), INTER_LINEAR | WARP_INVERSE_MAP, BORDER_CONSTANT,
					new Scalar(0.0));
			// To the nearest pixel, then finer
			matchTemplate(turned, tpl, result, TM_CCOEFF_NORMED);
			var best = best(result);
			if (best.score < EXACT_MATCH)
				return null;
			try (var shift = new Mat(2, 3, CV_32F);
					var criteria = new TermCriteria(TermCriteria.COUNT + TermCriteria.EPS, 50, 1e-4)) {
				OpenCVTools.putPixelsFloat(shift, new float[] {1, 0, best.x, 0, 1, best.y});
				double cc;
				try {
					cc = findTransformECC(tpl, turned, shift, MOTION_TRANSLATION, criteria, new Mat(), 3);
				} catch (RuntimeException e) {
					// Didn't settle: the nearest pixel will do
					return new Point2D.Double(best.x - EXACT_SEARCH, best.y - EXACT_SEARCH);
				}
				var v = OpenCVTools.extractPixels(shift, (float[])null);
				double dx = v[2] - EXACT_SEARCH, dy = v[5] - EXACT_SEARCH;
				// Wandered off: the nearest pixel will do
				if (cc < EXACT_MATCH || Math.hypot(dx - (best.x - EXACT_SEARCH), dy - (best.y - EXACT_SEARCH)) > 2)
					return new Point2D.Double(best.x - EXACT_SEARCH, best.y - EXACT_SEARCH);
				return new Point2D.Double(dx, dy);
			}
		}
	}

	/**
	 * Whether a piece's fit by the stain can be used: the stain alike enough once fitted, and the slide neither
	 * stretched nor squeezed by it compared with the outline's fit (both are read at the same µm per pixel). By the
	 * stain of other tissue the fit wanders off.
	 */
	static boolean trusted(AffineTransform fit, AffineTransform outline, double match) {
		if (!(match >= LEAST_FIT))
			return false;
		for (int column = 0; column < 2; column++) {
			double a = column == 0 ? Math.hypot(fit.getScaleX(), fit.getShearY()) : Math.hypot(fit.getShearX(), fit.getScaleY());
			double b = column == 0 ? Math.hypot(outline.getScaleX(), outline.getShearY())
					: Math.hypot(outline.getShearX(), outline.getScaleY());
			if (Math.abs(a / b - 1) > MOST_STRETCH)
				return false;
		}
		return true;
	}

	/** Takes away what changes over more than a few pixels. */
	private static void highPass(Mat mat) {
		try (var smooth = new Mat()) {
			GaussianBlur(mat, smooth, new Size(0, 0), 4);
			subtract(mat, smooth, mat);
		}
	}

	/**
	 * {@link #check} at the point and around it, 120 µm away on each side, with the median at each scale.
	 * Points with little tissue are left out, unless all have little.
	 */
	static Check checkAround(ImageServer<BufferedImage> first, ImageServer<BufferedImage> second,
			SlideAlignment alignment, double x, double y) throws IOException {
		var calibration = first.getPixelCalibration();
		double away = 120 / (calibration.hasPixelSizeMicrons() ? calibration.getAveragedPixelSizeMicrons() : DEFAULT_MPP);
		var checks = new ArrayList<Check>();
		for (double[] d : new double[][] {{0, 0}, {-1, 0}, {1, 0}, {0, -1}, {0, 1}}) {
			double px = x + d[0] * away, py = y + d[1] * away;
			checks.add(check(first, second, alignment.pieceOnFirst(px, py), px, py));
		}
		var used = checks.stream().filter(c -> c.tissue() >= 0.3).toList();
		if (used.isEmpty())
			used = checks;
		double[] median = new double[CHECK_UM.length];
		for (int i = 0; i < median.length; i++) {
			int scale = i;
			var values = used.stream().mapToDouble(c -> c.match()[scale]).sorted().toArray();
			median[i] = values.length % 2 == 1 ? values[values.length / 2]
					: (values[values.length / 2 - 1] + values[values.length / 2]) / 2;
		}
		return new Check(median, used.stream().mapToDouble(Check::tissue).average().orElse(0));
	}

	/** mm² of so many pixels at um µm per pixel. */
	private static double area(long pixels, double um) {
		return pixels * um * um * 1e-6;
	}

	/**
	 * Up to n places of the first slide, spread over the tissue both slides share, where the cells can be compared:
	 * well inside the tissue of both.
	 */
	static List<Point2D> places(ImageServer<BufferedImage> first, ImageServer<BufferedImage> second,
			SlideAlignment alignment, int n) throws IOException {
		var warnings = new ArrayList<String>();
		var a = new Slide(first, warnings).read(PIECE_UM, null);
		var b = new Slide(second, warnings).read(PIECE_UM, null);
		var candidates = new ArrayList<Point2D>();
		var toFull = a.toFull();
		var toB = b.toPicture();
		for (int y = 2; y < a.height - 2; y += 2) {
			for (int x = 2; x < a.width - 2; x += 2) {
				if (!a.inside(x, y, 2))
					continue;
				var p = toFull.transform(new Point2D.Double(x + 0.5, y + 0.5), null);
				if (!alignment.onBoth(p.getX(), p.getY()))
					continue;
				var q = toB.transform(alignment.pieceOnFirst(p.getX(), p.getY()).toSecond().transform(p, null), null);
				if (b.inside((int)q.getX(), (int)q.getY(), 1))
					candidates.add(p);
			}
		}
		if (candidates.isEmpty())
			return List.of();
		// Spread out: each next place is the one furthest from those chosen, starting nearest the middle
		double cx = candidates.stream().mapToDouble(Point2D::getX).average().orElse(0);
		double cy = candidates.stream().mapToDouble(Point2D::getY).average().orElse(0);
		var chosen = new ArrayList<Point2D>();
		chosen.add(candidates.stream().min(Comparator.comparingDouble(p -> p.distance(cx, cy))).orElseThrow());
		double[] nearest = new double[candidates.size()];
		java.util.Arrays.fill(nearest, Double.MAX_VALUE);
		while (chosen.size() < Math.min(n, candidates.size())) {
			var last = chosen.getLast();
			int best = -1;
			for (int i = 0; i < nearest.length; i++) {
				nearest[i] = Math.min(nearest[i], candidates.get(i).distance(last));
				if (best < 0 || nearest[i] > nearest[best])
					best = i;
			}
			if (nearest[best] <= 0)
				break;
			chosen.add(candidates.get(best));
		}
		return chosen;
	}

	private static void stopIf(BooleanSupplier cancelled) throws InterruptedIOException {
		if (cancelled.getAsBoolean())
			throw new InterruptedIOException("Cancelled");
	}

	private record Pose(double score, double angle, boolean mirrored, AffineTransform transform) {}

	/**
	 * Find where the source's tissue outline fits best on the target's, turned by each angle (degrees), mirrored or
	 * not. The transform goes from the source picture to the target picture.
	 */
	private static Pose sweep(Picture source, Picture target, double[] angles, boolean[] mirror,
			BooleanSupplier cancelled) throws InterruptedIOException {
		int pad = (int)Math.ceil(Math.hypot(source.width, source.height) / 2) + 2;
		var poses = new ArrayList<Pose>();
		try (var outline = source.blurredTissue(); var targetOutline = target.blurredTissue(); var padded = new Mat()) {
			copyMakeBorder(targetOutline, padded, pad, pad, pad, pad, BORDER_CONSTANT, new Scalar(0.0));
			for (boolean mirrored : mirror) {
				stopIf(cancelled);
				poses.addAll(IntStream.range(0, angles.length).parallel().mapToObj(i -> {
					if (cancelled.getAsBoolean())
						return null;
					double angle = angles[i];
					var turn = AffineTransform.getRotateInstance(Math.toRadians(angle));
					if (mirrored)
						turn.concatenate(AffineTransform.getScaleInstance(-1, 1));
					var box = turn.createTransformedShape(new Rectangle(0, 0, source.width, source.height)).getBounds2D();
					var m = new AffineTransform(turn);
					m.preConcatenate(AffineTransform.getTranslateInstance(-box.getX(), -box.getY()));
					int w = (int)Math.ceil(box.getWidth()) + 1, h = (int)Math.ceil(box.getHeight()) + 1;
					try (var turned = new Mat(); var result = new Mat(); var warp = toMat(m)) {
						warpAffine(outline, turned, warp, new Size(w, h), INTER_LINEAR, BORDER_CONSTANT, new Scalar(0.0));
						matchTemplate(padded, turned, result, TM_CCOEFF_NORMED);
						var best = best(result);
						m.preConcatenate(AffineTransform.getTranslateInstance(best.x - pad, best.y - pad));
						return new Pose(best.score, angle, mirrored, m);
					}
				}).filter(p -> p != null).toList());
			}
		}
		stopIf(cancelled);
		return poses.stream().max(Comparator.comparingDouble(Pose::score)).orElseThrow();
	}

	private record Best(double score, int x, int y) {}

	private static Best best(Mat result) {
		try (var max = new DoublePointer(1); var loc = new Point()) {
			minMaxLoc(result, (DoublePointer)null, max, null, loc, null);
			double score = max.get();
			return new Best(Double.isFinite(score) ? score : -1, loc.x(), loc.y());
		}
	}

	/**
	 * Fit the warp (from the target's picture to the source's) by the stain, where the mask is set on the source.
	 * @return the correlation once fitted
	 */
	private static double ecc(Picture target, Picture source, AffineTransform warp, Mat mask, int motion) {
		try (var t = target.darkMat(); var s = source.darkMat(); var w = toMat(warp);
				var criteria = new TermCriteria(TermCriteria.COUNT + TermCriteria.EPS, 100, 1e-5)) {
			double cc = findTransformECC(t, s, w, motion, criteria, mask, 5);
			var values = OpenCVTools.extractPixels(w, (float[])null);
			warp.setTransform(values[0], values[3], values[1], values[4], values[2], values[5]);
			return cc;
		}
	}

	/**
	 * An 8-bit picture. Not with {@link OpenCVTools#putPixelsUnsigned}, which puts every value at the first pixel of
	 * an unsigned 8-bit Mat.
	 */
	private static Mat byteMat(byte[] values, int width, int height) {
		var mat = new Mat(height, width, CV_8U);
		try (UByteIndexer idx = mat.createIndexer()) {
			for (int y = 0; y < height; y++)
				for (int x = 0; x < width; x++)
					idx.put(y, x, values[y * width + x] & 0xff);
		}
		return mat;
	}

	private static Mat toMat(AffineTransform t) {
		var mat = new Mat(2, 3, CV_32F);
		OpenCVTools.putPixelsFloat(mat, new float[] {
				(float)t.getScaleX(), (float)t.getShearX(), (float)t.getTranslateX(),
				(float)t.getShearY(), (float)t.getScaleY(), (float)t.getTranslateY()});
		return mat;
	}

	/** a after b after c. */
	private static AffineTransform concat(AffineTransform a, AffineTransform b, AffineTransform c) {
		var t = new AffineTransform(a);
		t.concatenate(b);
		t.concatenate(c);
		return t;
	}

	static AffineTransform inverse(AffineTransform t) {
		try {
			return t.createInverse();
		} catch (NoninvertibleTransformException e) {
			throw new IllegalArgumentException(e);
		}
	}

	private static Rectangle2D grow(Rectangle2D r, double by) {
		return new Rectangle2D.Double(r.getX() - by, r.getY() - by, r.getWidth() + 2 * by, r.getHeight() + 2 * by);
	}

	/** A slide, read at a scale in µm per pixel. */
	private static final class Slide {

		final ImageServer<BufferedImage> server;
		final double mpp;

		Slide(ImageServer<BufferedImage> server, List<String> warnings) {
			this.server = server;
			var calibration = server.getPixelCalibration();
			if (calibration.hasPixelSizeMicrons()) {
				mpp = calibration.getAveragedPixelSizeMicrons();
			} else {
				mpp = DEFAULT_MPP;
				warnings.add(server.getMetadata().getName() + " doesn't say its pixel size: taken to be "
						+ DEFAULT_MPP + " µm.");
			}
		}

		/** The region (full-resolution pixels; null for all of it) at um µm per pixel. */
		Picture read(double um, Rectangle2D region) throws IOException {
			double ds = Math.max(1, um / mpp);
			var r = region == null ? new Rectangle(0, 0, server.getWidth(), server.getHeight())
					: region.getBounds().intersection(new Rectangle(0, 0, server.getWidth(), server.getHeight()));
			if (r.isEmpty())
				throw new IOException("The region is outside the slide.");
			var img = server.readRegion(RegionRequest.createInstance(server.getPath(), ds, r.x, r.y, r.width, r.height));
			return new Picture(img, r.x, r.y, ds);
		}

		/** A square picture of size px around a point, at um µm per pixel, with glass beyond the slide's edge. */
		Picture around(double um, double x, double y, int px) throws IOException {
			double ds = um / mpp;
			double half = px * ds / 2;
			var r = new Rectangle((int)Math.floor(x - half), (int)Math.floor(y - half), (int)Math.ceil(2 * half),
					(int)Math.ceil(2 * half));
			var inside = r.intersection(new Rectangle(0, 0, server.getWidth(), server.getHeight()));
			var out = new BufferedImage(px, px, BufferedImage.TYPE_INT_RGB);
			var g = out.createGraphics();
			g.setColor(java.awt.Color.WHITE);
			g.fillRect(0, 0, px, px);
			if (!inside.isEmpty()) {
				// Never finer than the slide's own pixels: those are scaled up when drawn
				var img = server.readRegion(RegionRequest.createInstance(server.getPath(), Math.max(ds, 1),
						inside.x, inside.y, inside.width, inside.height));
				g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
						java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
				g.drawImage(img, (int)Math.round((inside.x - r.x) / ds), (int)Math.round((inside.y - r.y) / ds),
						(int)Math.round(inside.width / ds), (int)Math.round(inside.height / ds), null);
			}
			g.dispose();
			return new Picture(out, r.x, r.y, ds);
		}
	}

	/** Pixels of a slide at one scale, and where they are on it. */
	static final class Picture {

		final int width, height;
		final double x, y, ds;
		/** 1 where there is tissue. */
		final byte[] tissue;
		/** 255 minus the grey value. */
		final float[] dark;

		Picture(BufferedImage img, double x, double y, double ds) {
			this.width = img.getWidth();
			this.height = img.getHeight();
			this.x = x;
			this.y = y;
			// The picture may be a little larger or smaller than the region over ds
			this.ds = ds;
			int[] rgb = img.getRGB(0, 0, width, height, null, 0, width);
			tissue = new byte[rgb.length];
			dark = new float[rgb.length];
			for (int i = 0; i < rgb.length; i++) {
				int r = (rgb[i] >> 16) & 0xff, g = (rgb[i] >> 8) & 0xff, b = rgb[i] & 0xff;
				int max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
				// Coloured and not glass: leaves out glass, black marks and the dark edge of a scan
				boolean coloured = max > 0 && 255 * (max - min) > 25 * max;
				tissue[i] = (byte)(coloured && min < 220 ? 1 : 0);
				dark[i] = 255 - (0.299f * r + 0.587f * g + 0.114f * b);
			}
		}

		AffineTransform toFull() {
			var t = AffineTransform.getTranslateInstance(x, y);
			t.scale(ds, ds);
			return t;
		}

		AffineTransform toPicture() {
			return inverse(toFull());
		}

		Rectangle2D fullBounds() {
			return new Rectangle2D.Double(x, y, width * ds, height * ds);
		}

		long tissueCount() {
			long n = 0;
			for (byte t : tissue)
				n += t;
			return n;
		}

		/** Whether every pixel within r of (x, y) is tissue. */
		boolean inside(int x, int y, int r) {
			if (x - r < 0 || y - r < 0 || x + r >= width || y + r >= height)
				return false;
			for (int dy = -r; dy <= r; dy++)
				for (int dx = -r; dx <= r; dx++)
					if (tissue[(y + dy) * width + x + dx] == 0)
						return false;
			return true;
		}

		/** Tissue pixels within the pieces. */
		long tissueIn(List<Found> pieces) {
			if (pieces.isEmpty())
				return 0;
			var labels = pieces.getFirst().labels();
			var kept = new java.util.HashSet<Integer>();
			for (var piece : pieces)
				kept.add(piece.label());
			long n = 0;
			for (int i = 0; i < tissue.length; i++)
				if (tissue[i] != 0 && kept.contains(labels[i]))
					n++;
			return n;
		}

		double tissueShare() {
			return tissueCount() / (double)tissue.length;
		}

		Point2D tissueCentre() {
			double sx = 0, sy = 0;
			long n = 0;
			for (int i = 0; i < tissue.length; i++) {
				if (tissue[i] != 0) {
					sx += i % width;
					sy += i / width;
					n++;
				}
			}
			return n == 0 ? new Point2D.Double(width / 2.0, height / 2.0) : new Point2D.Double(sx / n, sy / n);
		}

		Rectangle2D tissueBounds() {
			int x0 = width, y0 = height, x1 = -1, y1 = -1;
			for (int i = 0; i < tissue.length; i++) {
				if (tissue[i] != 0) {
					int px = i % width, py = i / width;
					x0 = Math.min(x0, px);
					y0 = Math.min(y0, py);
					x1 = Math.max(x1, px);
					y1 = Math.max(y1, py);
				}
			}
			return x1 < 0 ? new Rectangle2D.Double(0, 0, width, height)
					: new Rectangle2D.Double(x0, y0, x1 - x0 + 1, y1 - y0 + 1);
		}

		Mat tissueMat() {
			var values = new byte[tissue.length];
			for (int i = 0; i < values.length; i++)
				values[i] = (byte)(tissue[i] == 0 ? 0 : 255);
			return byteMat(values, width, height);
		}

		Mat blurredTissue() {
			var mat = new Mat(height, width, CV_32F);
			var values = new float[tissue.length];
			for (int i = 0; i < values.length; i++)
				values[i] = tissue[i];
			OpenCVTools.putPixelsFloat(mat, values);
			GaussianBlur(mat, mat, new Size(0, 0), 2);
			return mat;
		}

		Mat darkMat() {
			var mat = new Mat(height, width, CV_32F);
			OpenCVTools.putPixelsFloat(mat, dark);
			return mat;
		}

		/** A piece of tissue: its label among this picture's pieces, and its bounds in this picture. */
		record Found(int label, Rectangle bounds, int[] labels, int labelsWidth) {}

		/** The pieces of tissue, largest first; tissue closer than join pixels is one piece. */
		List<Found> pieces(int join) {
			try (var mask = tissueMat(); var joined = new Mat(); var labels = new Mat(); var stats = new Mat();
					var centroids = new Mat();
					var kernel = getStructuringElement(MORPH_ELLIPSE, new Size(2 * join + 1, 2 * join + 1))) {
				dilate(mask, joined, kernel);
				int n = connectedComponentsWithStats(joined, labels, stats, centroids, 8, CV_32S);
				int[] label = new int[width * height];
				try (IntIndexer idx = labels.createIndexer()) {
					for (int y = 0; y < height; y++)
						for (int x = 0; x < width; x++)
							label[y * width + x] = idx.get(y, x);
				}
				long[] count = new long[n];
				long total = 0;
				for (int i = 0; i < label.length; i++) {
					if (tissue[i] != 0) {
						count[label[i]]++;
						total++;
					}
				}
				var found = new ArrayList<Found>();
				try (IntIndexer idx = stats.createIndexer()) {
					for (int i = 1; i < n; i++) {
						if (count[i] < Math.max(100, LEAST_PIECE * total))
							continue;
						found.add(new Found(i, new Rectangle((int)idx.get(i, 0), (int)idx.get(i, 1),
								(int)idx.get(i, 2), (int)idx.get(i, 3)), label, width));
					}
				}
				found.sort(Comparator.comparingDouble((Found f) -> -count[f.label()]));
				return found.size() > MAX_PIECES ? found.subList(0, MAX_PIECES) : found;
			}
		}

		/** Where the piece is in this picture, which the piece was found in. */
		Mat mask(Found piece) {
			var values = new byte[width * height];
			for (int i = 0; i < values.length; i++)
				values[i] = (byte)(piece.labels()[i] == piece.label() ? 255 : 0);
			return byteMat(values, width, height);
		}

		/** The tissue of this picture that is within a piece found in another picture of the same slide. */
		Mat maskWithin(Found piece, Picture foundIn) {
			var values = new byte[width * height];
			var toOther = concat(foundIn.toPicture(), toFull(), new AffineTransform());
			var p = new Point2D.Double();
			for (int y = 0; y < height; y++) {
				for (int x = 0; x < width; x++) {
					int i = y * width + x;
					if (tissue[i] == 0)
						continue;
					toOther.transform(new Point2D.Double(x + 0.5, y + 0.5), p);
					int ox = (int)p.x, oy = (int)p.y;
					if (ox >= 0 && oy >= 0 && ox < foundIn.width && oy < foundIn.height
							&& piece.labels()[oy * piece.labelsWidth() + ox] == piece.label())
						values[i] = (byte)255;
				}
			}
			return byteMat(values, width, height);
		}
	}

}
