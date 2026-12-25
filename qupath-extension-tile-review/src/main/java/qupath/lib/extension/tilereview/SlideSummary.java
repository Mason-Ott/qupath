package qupath.lib.extension.tilereview;

import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import qupath.lib.analysis.algorithms.EstimateStainVectors;
import qupath.lib.color.ColorDeconvolutionStains;
import qupath.lib.color.StainVector;
import qupath.lib.common.GeneralTools;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.regions.RegionRequest;

/**
 * How alike two slides are: a score, what it most likely means, and what it is made of.
 */
class SlideSummary {

	private static final Logger logger = LoggerFactory.getLogger(SlideSummary.class);

	/** Places where the cells are compared. */
	static final int PLACES = 12;
	/** At or above this, the cells at a place are the same; at or below {@link #DIFFERENT}, different. */
	static final double SAME = 0.7;
	static final double DIFFERENT = 0.3;
	/** µm per pixel of the pictures the stains are estimated from. */
	private static final double STAIN_UM = 16;

	/** One line of the summary: what it is about, what was found, and how to read it. */
	record Row(String name, String value, String detail) {}

	/** Out of 100, or NaN if there is too little to say. */
	final double score;
	final String verdict;
	final List<Row> rows;
	/** Scan details: a name and the value for each slide. */
	final List<String[]> scan;
	final String scanNote;

	private SlideSummary(double score, String verdict, List<Row> rows, List<String[]> scan, String scanNote) {
		this.score = score;
		this.verdict = verdict;
		this.rows = List.copyOf(rows);
		this.scan = List.copyOf(scan);
		this.scanNote = scanNote;
	}

	/**
	 * @param alignment null if the slides could not be lined up
	 * @param failure why not, if they couldn't
	 */
	static SlideSummary compute(ImageServer<BufferedImage> first, ImageServer<BufferedImage> second,
			SlideAlignment alignment, String failure, BooleanSupplier cancelled, Consumer<String> progress)
			throws InterruptedIOException {
		String a = name(first), b = name(second);
		var rows = new ArrayList<Row>();
		double weighted = 0, weights = 0;

		// A copy of the same file: nothing more to measure. Measuring would come out a little under 1, as the
		// pictures compared are resampled.
		if (alignment != null && alignment.identical) {
			rows.add(new Row("Layout", "Lined up exactly: the same size, not moved or turned",
					shared(alignment, a, b)));
			String same = "Every square of tissue compared at full resolution is the same, pixel for pixel.";
			rows.add(new Row("Tissue structure", "Identical", same));
			rows.add(new Row("Stain colour", "Identical", same));
			rows.add(new Row("Cells", "Identical", same));
			var scan = new ArrayList<String[]>();
			var note = scanDetails(first, second, scan);
			return new SlideSummary(100, "The same scan: the two files hold the same image (one is a copy of the other).",
					rows, scan, note);
		}

		// Layout and structure
		if (alignment != null) {
			rows.add(new Row("Layout", layout(alignment, a, b), shared(alignment, a, b)));
			if (!Double.isNaN(alignment.outlineMatch)) {
				double glands = alignment.match();
				rows.add(new Row("Tissue structure",
						String.format("Outline %.2f · ", alignment.outlineMatch)
								+ (Double.isNaN(glands) ? "glands don't line up" : String.format("glands %.2f", glands)),
						"How alike the outline of the tissue and the glands are, once lined up. The same section scanned "
								+ "twice gives about 1 for both; another section of the same tissue gives a high outline "
								+ "and glands of about 0.3 to 0.5."));
				// Glands that can't be fitted at all don't match
				weighted += 0.2 * clamp(alignment.outlineMatch) + 0.3 * clamp(glands);
				weights += 0.5;
			} else {
				rows.add(new Row("Tissue structure", "Not measured",
						"The slides were lined up by hand, so only the cells are compared."));
			}
		} else {
			rows.add(new Row("Layout", "Not lined up", failure == null ? "" : failure));
		}

		// Stain colour
		stopIf(cancelled);
		progress.accept("Comparing the stain colours");
		var stains = stains(first, second, alignment);
		if (stains != null) {
			rows.add(new Row("Stain colour", stains.verdict(), stains.detail(b)));
			// Slides stained in the same lab are alike whatever the tissue, so this counts for little
			weighted += 0.1 * stains.score();
			weights += 0.1;
		} else {
			rows.add(new Row("Stain colour", "Not measured", "The stains could not be estimated."));
		}

		// Cells
		Cells cells = null;
		if (alignment != null) {
			cells = cells(first, second, alignment, cancelled, progress);
			rows.add(new Row("Cells", cells.verdict(), cells.detail()));
			if (cells.checked() > 0) {
				weighted += 0.4 * clamp(cells.median());
				weights += 0.4;
			}
		}

		// Slides that couldn't be lined up have only their stain colours to go on, which says nothing about the tissue
		double score = alignment == null || weights == 0 ? Double.NaN : 100 * weighted / weights;
		var verdict = verdict(alignment, failure, cells);
		var scan = new ArrayList<String[]>();
		var note = scanDetails(first, second, scan);
		return new SlideSummary(score, verdict, rows, scan, note);
	}

	/** The summary as plain text, to paste elsewhere; the scan details with tabs between the columns. */
	String asText(String first, String second) {
		var text = new StringBuilder();
		text.append("Comparing ").append(first).append(" with ").append(second).append('\n');
		text.append("How alike: ").append(Double.isNaN(score) ? "not measured" : String.format("%.0f out of 100", score))
				.append('\n').append(verdict).append("\n\n");
		for (var row : rows) {
			text.append(row.name()).append(": ").append(row.value()).append('\n');
			if (!row.detail().isEmpty())
				text.append("    ").append(row.detail()).append('\n');
		}
		if (!scan.isEmpty()) {
			text.append("\nScan details\t").append(first).append('\t').append(second).append('\n');
			for (var line : scan)
				text.append(String.join("\t", line)).append('\n');
		}
		if (!scanNote.isEmpty())
			text.append(scanNote).append('\n');
		return text.toString();
	}

	static String name(ImageServer<BufferedImage> server) {
		return GeneralTools.stripExtension(server.getMetadata().getName());
	}

	private static double clamp(double v) {
		return Double.isNaN(v) ? 0 : Math.max(0, Math.min(1, v));
	}

	private static void stopIf(BooleanSupplier cancelled) throws InterruptedIOException {
		if (cancelled.getAsBoolean())
			throw new InterruptedIOException("Cancelled");
	}

	/** What the evidence most likely means. */
	private static String verdict(SlideAlignment alignment, String failure, Cells cells) {
		if (alignment == null)
			return "Probably not the same tissue: the slides could not be lined up.";
		boolean byHand = Double.isNaN(alignment.outlineMatch);
		double glands = alignment.match();
		if (cells != null && cells.checked() >= 3) {
			if (cells.same() >= 0.75 * cells.checked())
				return "The same section: scanned twice, or a copy.";
			if (cells.different() >= 0.75 * cells.checked()) {
				if (byHand)
					return "Not the same section: the cells differ everywhere they were compared.";
				if (alignment.outlineMatch >= 0.75 && glands >= 0.2)
					return "The same tissue, but another section of it (for example another level of the same block).";
				return "Probably different tissue: the cells differ, and the tissue only lines up in part.";
			}
		}
		if (!byHand && alignment.outlineMatch < 0.6)
			return "Probably different tissue: the outlines only line up in part.";
		return "Not clear: compare the slides by eye.";
	}

	private static String layout(SlideAlignment alignment, String a, String b) {
		if (Double.isNaN(alignment.outlineMatch))
			return "Lined up by hand";
		var small = alignment.secondOnFirst ? b : a;
		var large = alignment.secondOnFirst ? a : b;
		var text = new StringBuilder();
		if (alignment.tissueRatio >= 0.8)
			text.append(small).append(" lines up with ").append(large);
		else
			text.append(small).append(" lies ").append(where(alignment.whereX, alignment.whereY)).append(" of ").append(large);
		double turn = alignment.rotation();
		text.append(Math.abs(turn) >= 0.5 ? String.format(" · turned %.1f°", Math.abs(turn)) : " · same orientation");
		if (alignment.mirrored)
			text.append(" · mirrored");
		text.append(alignment.pieces.size() == 1 ? " · 1 piece" : " · " + alignment.pieces.size() + " pieces");
		return text.toString();
	}

	private static String shared(SlideAlignment alignment, String a, String b) {
		if (Double.isNaN(alignment.tissueShared))
			return "";
		var text = String.format("Tissue lined up: %.0f%% of %s's, %.0f%% of %s's (%.0f and %.0f mm² of tissue).",
				percent(alignment.tissueShared, alignment.tissueFirst), a,
				percent(alignment.tissueShared, alignment.tissueSecond), b,
				alignment.tissueFirst, alignment.tissueSecond);
		if (alignment.mirrored)
			text += " The viewer can't show a slide mirrored, so it isn't turned to match.";
		for (var warning : alignment.warnings)
			text += " " + warning;
		return text;
	}

	private static double percent(double part, double whole) {
		return Math.min(100, 100 * part / whole);
	}

	private static String where(double x, double y) {
		if (Double.isNaN(x + y))
			return "on the slide";
		String across = x < 0.35 ? "left" : x > 0.65 ? "right" : "";
		String down = y < 0.35 ? "top" : y > 0.65 ? "bottom" : "";
		if (across.isEmpty() && down.isEmpty())
			return "in the middle";
		if (across.isEmpty() || down.isEmpty())
			return "on the " + across + down;
		return "at the " + down + " " + across;
	}

	/** The cells compared at places spread over the tissue both share. */
	record Cells(int checked, int same, int different, double median) {

		String verdict() {
			if (checked == 0)
				return "Not compared";
			if (same >= 0.75 * checked)
				return String.format("The same at %d of %d places", same, checked);
			if (different >= 0.75 * checked)
				return String.format("Different at %d of %d places", different, checked);
			return String.format("Same at %d, different at %d of %d places", same, different, checked);
		}

		String detail() {
			if (checked == 0)
				return "No place had enough tissue on both slides.";
			return String.format("Median likeness of the cells: %.2f. The same section scanned twice gives over 0.9, "
					+ "another section of the same tissue under 0.1.", median);
		}
	}

	private static Cells cells(ImageServer<BufferedImage> first, ImageServer<BufferedImage> second,
			SlideAlignment alignment, BooleanSupplier cancelled, Consumer<String> progress) throws InterruptedIOException {
		progress.accept("Choosing places to compare the cells");
		List<Point2D> places;
		try {
			places = SlideAlignment.places(first, second, alignment, PLACES);
		} catch (IOException e) {
			logger.warn("Could not choose places to compare", e);
			return new Cells(0, 0, 0, Double.NaN);
		}
		var done = new AtomicInteger();
		progress.accept(String.format("Comparing the cells: 0 of %d places", places.size()));
		var pool = Executors.newFixedThreadPool(4, r -> {
			var thread = new Thread(r, "tile-review-cells");
			thread.setDaemon(true);
			return thread;
		});
		try {
			var futures = new ArrayList<Future<SlideAlignment.Check>>();
			for (var p : places) {
				futures.add(pool.submit(() -> {
					if (cancelled.getAsBoolean())
						return null;
					var check = SlideAlignment.check(first, second, alignment.pieceOnFirst(p.getX(), p.getY()),
							p.getX(), p.getY());
					progress.accept(String.format("Comparing the cells: %d of %d places", done.incrementAndGet(),
							places.size()));
					return check;
				}));
			}
			var values = new ArrayList<Double>();
			int same = 0, different = 0;
			for (var future : futures) {
				SlideAlignment.Check check;
				try {
					check = future.get();
				} catch (ExecutionException e) {
					logger.warn("Could not compare the cells at a place", e.getCause());
					continue;
				}
				stopIf(cancelled);
				if (check == null || check.tissue() < 0.3)
					continue;
				double[] m = check.match();
				double fine = m[1], finest = m[2];
				values.add((fine + finest) / 2);
				if (Math.min(fine, finest) >= SAME)
					same++;
				else if (Math.max(fine, finest) <= DIFFERENT)
					different++;
			}
			stopIf(cancelled);
			double median = Double.NaN;
			if (!values.isEmpty()) {
				var sorted = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
				median = sorted.length % 2 == 1 ? sorted[sorted.length / 2]
						: (sorted[sorted.length / 2 - 1] + sorted[sorted.length / 2]) / 2;
			}
			return new Cells(values.size(), same, different, median);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new InterruptedIOException("Interrupted");
		} finally {
			pool.shutdownNow();
		}
	}

	/** The stains of both slides compared: how far apart in colour (degrees), and the second's strength over the first's. */
	record Stains(double angleH, double angleE, double ratioH, double ratioE) {

		double score() {
			double colour = Math.max(0, 1 - (angleH + angleE) / 2 / 20);
			double strength = Math.sqrt(Math.min(ratioH, 1 / ratioH) * Math.min(ratioE, 1 / ratioE));
			return clamp(colour * strength);
		}

		private boolean within(double degrees, double ratio) {
			return angleH < degrees && angleE < degrees && Math.max(ratioH, 1 / ratioH) < ratio
					&& Math.max(ratioE, 1 / ratioE) < ratio;
		}

		String verdict() {
			return within(5, 1.25) ? "Alike" : within(10, 1.5) ? "A little different" : "Different";
		}

		String detail(String second) {
			return String.format("Haematoxylin %.1f° apart in colour, %.2f× as strong in %s; eosin %.1f° apart, %.2f×. "
					+ "Under 5° and within 0.8 to 1.25× is as alike as two scans of one slide usually are.",
					angleH, ratioH, second, angleE, ratioE);
		}
	}

	/** Estimate the stains of both slides, over the tissue they share if they were lined up. */
	private static Stains stains(ImageServer<BufferedImage> first, ImageServer<BufferedImage> second,
			SlideAlignment alignment) {
		try {
			Rectangle2D regionA = null, regionB = null;
			if (alignment != null && !Double.isNaN(alignment.outlineMatch)) {
				for (var piece : alignment.pieces) {
					regionA = regionA == null ? piece.first() : regionA.createUnion(piece.first());
					regionB = regionB == null ? piece.second() : regionB.createUnion(piece.second());
				}
			}
			var a = estimate(first, regionA);
			var b = estimate(second, regionB);
			if (a == null || b == null)
				return null;
			return new Stains(
					StainVector.computeAngle(a.stains.getStain(1), b.stains.getStain(1)),
					StainVector.computeAngle(a.stains.getStain(2), b.stains.getStain(2)),
					b.strengthH / a.strengthH, b.strengthE / a.strengthE);
		} catch (IOException | RuntimeException e) {
			logger.warn("Could not compare the stains", e);
			return null;
		}
	}

	private record Estimate(ColorDeconvolutionStains stains, double strengthH, double strengthE) {}

	private static Estimate estimate(ImageServer<BufferedImage> server, Rectangle2D region) throws IOException {
		var calibration = server.getPixelCalibration();
		double mpp = calibration.hasPixelSizeMicrons() ? calibration.getAveragedPixelSizeMicrons() : 0.25;
		double ds = Math.max(1, STAIN_UM / mpp);
		var all = new java.awt.Rectangle(0, 0, server.getWidth(), server.getHeight());
		var r = region == null ? all : region.getBounds().intersection(all);
		var img = server.readRegion(RegionRequest.createInstance(server.getPath(), ds, r.x, r.y, r.width, r.height));
		var stains = EstimateStainVectors.estimateStains(img,
				ColorDeconvolutionStains.makeDefaultColorDeconvolutionStains(
						ColorDeconvolutionStains.DefaultColorDeconvolutionStains.H_E), true);
		if (stains == null)
			return null;
		// Median amount of each stain where there is tissue, by the slide's own stains
		var inv = stains.getMatrixInverse();
		int[] rgb = img.getRGB(0, 0, img.getWidth(), img.getHeight(), null, 0, img.getWidth());
		var h = new double[rgb.length];
		var e = new double[rgb.length];
		int n = 0;
		for (int value : rgb) {
			int red = (value >> 16) & 0xff, green = (value >> 8) & 0xff, blue = value & 0xff;
			int max = Math.max(red, Math.max(green, blue)), min = Math.min(red, Math.min(green, blue));
			if (max == 0 || 255 * (max - min) <= 25 * max || min >= 220)
				continue;
			double odR = od(red, stains.getMaxRed()), odG = od(green, stains.getMaxGreen()), odB = od(blue, stains.getMaxBlue());
			h[n] = odR * inv[0][0] + odG * inv[1][0] + odB * inv[2][0];
			e[n] = odR * inv[0][1] + odG * inv[1][1] + odB * inv[2][1];
			n++;
		}
		if (n < 50)
			return null;
		return new Estimate(stains, median(h, n), median(e, n));
	}

	private static double od(int value, double max) {
		return -Math.log10(Math.max(value, 1) / max);
	}

	private static double median(double[] values, int n) {
		var sorted = Arrays.copyOf(values, n);
		Arrays.sort(sorted);
		return sorted[n / 2];
	}

	/** Fill the table of scan details, and say what they show. */
	private static String scanDetails(ImageServer<BufferedImage> first, ImageServer<BufferedImage> second,
			List<String[]> table) {
		var a = details(first);
		var b = details(second);
		for (var key : List.of("Size", "Pixel size", "Magnification", "Scanner", "Scanned")) {
			var x = a.getOrDefault(key, "—");
			var y = b.getOrDefault(key, "—");
			table.add(new String[] {key, x, y});
		}
		var note = new ArrayList<String>();
		var scannerA = a.get("Scanner");
		var scannerB = b.get("Scanner");
		if (scannerA != null && scannerB != null)
			note.add(scannerA.equals(scannerB) ? "Same scanner" : "Different scanners");
		var timeA = time(a.get("Scanned"));
		var timeB = time(b.get("Scanned"));
		if (timeA != null && timeB != null) {
			var apart = Duration.between(timeA, timeB).abs();
			note.add(apart.toHours() < 48 ? String.format("scanned %s apart", apart.toHours() >= 1
					? apart.toHours() + " h " + apart.toMinutesPart() + " min" : apart.toMinutes() + " min")
					: String.format("scanned %d days apart", apart.toDays()));
		}
		if (a.get("Size") != null && a.get("Size").equals(b.get("Size")))
			note.add("exactly the same size in pixels");
		if (note.isEmpty())
			return "";
		var text = String.join(", ", note) + ".";
		return Character.toUpperCase(text.charAt(0)) + text.substring(1);
	}

	private static final DateTimeFormatter SCANNED = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

	private static LocalDateTime time(String text) {
		if (text == null)
			return null;
		try {
			return LocalDateTime.parse(text, SCANNED);
		} catch (DateTimeParseException e) {
			return null;
		}
	}

	/** Details of one slide: from QuPath, and for Aperio slides from the file's description. */
	private static Map<String, String> details(ImageServer<BufferedImage> server) {
		var map = new LinkedHashMap<String, String>();
		map.put("Size", String.format("%,d × %,d px", server.getWidth(), server.getHeight()));
		var calibration = server.getPixelCalibration();
		if (calibration.hasPixelSizeMicrons())
			map.put("Pixel size", GeneralTools.formatNumber(calibration.getAveragedPixelSizeMicrons(), 4) + " µm");
		double magnification = server.getMetadata().getMagnification();
		if (!Double.isNaN(magnification))
			map.put("Magnification", GeneralTools.formatNumber(magnification, 1) + "×");
		var uris = server.getURIs();
		if (uris.size() == 1) {
			var path = GeneralTools.toPath(uris.iterator().next());
			if (path != null && path.getFileName().toString().toLowerCase().matches(".*\\.(svs|tif|tiff)")) {
				var aperio = aperio(path);
				if (aperio.containsKey("ScanScope ID"))
					map.put("Scanner", aperio.get("ScanScope ID"));
				var date = aperio.get("Date");
				var time = aperio.get("Time");
				if (date != null) {
					try {
						var day = java.time.LocalDate.parse(date, DateTimeFormatter.ofPattern("MM/dd/yy"));
						map.put("Scanned", day + (time == null ? "" : " " + time));
					} catch (DateTimeParseException e) {
						map.put("Scanned", date + (time == null ? "" : " " + time));
					}
				}
				if (!map.containsKey("Magnification") && aperio.containsKey("AppMag"))
					map.put("Magnification", aperio.get("AppMag") + "×");
			}
		}
		return map;
	}

	/** Only these are read from an Aperio description: never its file name, which can identify the patient. */
	private static final List<String> APERIO_KEYS = List.of("ScanScope ID", "Date", "Time", "AppMag");

	/** The allowed key = value pairs of the description of the first image in a TIFF file. */
	static Map<String, String> aperio(Path file) {
		var map = new LinkedHashMap<String, String>();
		var description = description(file);
		if (description == null)
			return map;
		for (var part : description.split("\\|")) {
			int eq = part.indexOf('=');
			if (eq < 0)
				continue;
			var key = part.substring(0, eq).trim();
			if (APERIO_KEYS.contains(key))
				map.put(key, part.substring(eq + 1).trim());
		}
		return map;
	}

	/** The ImageDescription tag of the first image of a TIFF or BigTIFF file, or null. */
	private static String description(Path file) {
		if (!Files.isRegularFile(file))
			return null;
		try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
			var header = read(channel, 0, 16);
			var order = header.get(0) == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
			header.order(order);
			int magic = header.getShort(2) & 0xffff;
			boolean big = magic == 43;
			if (magic != 42 && !big)
				return null;
			long ifd = big ? header.getLong(8) : header.getInt(4) & 0xffffffffL;
			var count = read(channel, ifd, big ? 8 : 2).order(order);
			long entries = big ? count.getLong(0) : count.getShort(0) & 0xffff;
			int size = big ? 20 : 12;
			var table = read(channel, ifd + (big ? 8 : 2), (int)Math.min(entries, 1000) * size).order(order);
			for (int i = 0; i < Math.min(entries, 1000); i++) {
				int at = i * size;
				int tag = table.getShort(at) & 0xffff;
				if (tag != 270)
					continue;
				long n = big ? table.getLong(at + 4) : table.getInt(at + 4) & 0xffffffffL;
				n = Math.min(n, 1 << 16);
				ByteBuffer value;
				if (n <= (big ? 8 : 4)) {
					value = table.slice(at + (big ? 12 : 8), (int)n);
				} else {
					long offset = big ? table.getLong(at + 12) : table.getInt(at + 8) & 0xffffffffL;
					value = read(channel, offset, (int)n);
				}
				var bytes = new byte[value.remaining()];
				value.get(bytes);
				return new String(bytes, StandardCharsets.ISO_8859_1).replace("\0", "");
			}
		} catch (IOException | RuntimeException e) {
			logger.debug("Could not read the description of {}", file, e);
		}
		return null;
	}

	private static ByteBuffer read(FileChannel channel, long position, int n) throws IOException {
		var buffer = ByteBuffer.allocate(n);
		while (buffer.hasRemaining()) {
			if (channel.read(buffer, position + buffer.position()) < 0)
				throw new IOException("Unexpected end of file");
		}
		return buffer.flip();
	}

}
