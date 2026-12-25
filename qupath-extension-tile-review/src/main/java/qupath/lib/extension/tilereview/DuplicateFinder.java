package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.ImageServerProvider;

/**
 * Looks through many slides for copies, second scans and other sections of the same tissue. First every slide is
 * described ({@link SlidePrint}) and each is paired with those that look most like it; then those pairs are compared
 * properly, as in the Compare slides tab. Both steps keep what they have done in the reviews folder, so this can be
 * stopped and started again.
 */
class DuplicateFinder {

	private static final Logger logger = LoggerFactory.getLogger(DuplicateFinder.class);

	static final String PRINTS = "slide-prints.json";
	static final String RESULTS = "duplicates.csv";
	private static final String HEADER = "slide,other,score,verdict,unlikeness";

	/** Each slide is paired with at most this many of those most like it, */
	private static final int NEAREST = 3;
	/** that are no more unlike it than this. Copies and second scans are under 0.2. */
	static final double MOST_UNLIKE = 0.35;

	/** The same for a wider search, which also finds most other sections of the same tissue, and much else. */
	private static final int WIDER_NEAREST = 6;
	private static final double WIDER_MOST_UNLIKE = 0.5;

	/** @param unlikeness how unlike their descriptions are */
	record Pair(String slide, String other, double unlikeness) {}

	/** @param score how alike, out of 100, or NaN if it couldn't be measured */
	record Result(String slide, String other, double score, String verdict, double unlikeness) {}

	/** The pairs worth comparing, the most alike first. */
	static List<Pair> shortlist(Map<String, SlidePrint> prints, boolean wider) {
		int nearest = wider ? WIDER_NEAREST : NEAREST;
		double mostUnlike = wider ? WIDER_MOST_UNLIKE : MOST_UNLIKE;
		var pairs = new LinkedHashMap<String, Pair>();
		for (var slide : prints.entrySet()) {
			prints.entrySet().stream()
					.filter(o -> !o.getKey().equals(slide.getKey()))
					.map(o -> {
						var a = slide.getKey().compareTo(o.getKey()) < 0 ? slide.getKey() : o.getKey();
						var b = a.equals(slide.getKey()) ? o.getKey() : slide.getKey();
						return new Pair(a, b, slide.getValue().distance(o.getValue()));
					})
					.filter(p -> p.unlikeness() <= mostUnlike)
					.sorted(Comparator.comparingDouble(Pair::unlikeness))
					.limit(nearest)
					.forEach(p -> pairs.put(p.slide() + "," + p.other(), p));
		}
		return pairs.values().stream().sorted(Comparator.comparingDouble(Pair::unlikeness)).toList();
	}

	static List<Result> read(Path reviews) throws IOException {
		var file = reviews.resolve(RESULTS);
		var results = new ArrayList<Result>();
		if (!Files.exists(file))
			return results;
		for (var line : Files.readAllLines(file)) {
			if (line.equals(HEADER) || line.isBlank())
				continue;
			// The verdict is quoted, and may have commas
			int first = line.indexOf('"'), last = line.lastIndexOf('"');
			if (first < 0 || last <= first)
				continue;
			// A pair without a score has an empty cell there
			var start = line.substring(0, first).split(",", -1);
			results.add(new Result(start[0], start[1], start[2].isEmpty() ? Double.NaN : Double.parseDouble(start[2]),
					line.substring(first + 1, last).replace("\"\"", "\""),
					Double.parseDouble(line.substring(last + 2))));
		}
		return results;
	}

	private static String line(Result r) {
		return String.join(",", r.slide(), r.other(), Double.isNaN(r.score()) ? "" : Long.toString(Math.round(r.score())),
				"\"" + r.verdict().replace("\"", "\"\"") + "\"", String.format(java.util.Locale.ROOT, "%.3f", r.unlikeness()));
	}

	/** Describe the slides that haven't been yet. */
	static Map<String, SlidePrint> describe(Path reviews, Map<String, Path> slides, BooleanSupplier cancelled,
			Consumer<String> progress) throws IOException {
		var file = reviews.resolve(PRINTS);
		Map<String, SlidePrint> prints = new ConcurrentHashMap<>();
		if (Files.exists(file)) {
			Map<String, SlidePrint> saved = new Gson().fromJson(Files.readString(file),
					new TypeToken<Map<String, SlidePrint>>() {}.getType());
			if (saved != null)
				prints.putAll(saved);
		}
		var todo = slides.entrySet().stream().filter(s -> !prints.containsKey(s.getKey())).toList();
		var done = new AtomicInteger();
		try {
			inParallel(8, todo, cancelled, slide -> {
				try (var server = open(slide.getValue())) {
					prints.put(slide.getKey(), SlidePrint.of(server));
				} catch (Exception e) {
					logger.warn("Could not look at {}: {}", slide.getKey(), e.getMessage());
				}
				int n = done.incrementAndGet();
				progress.accept(String.format("Looking at the slides: %,d of %,d", n, todo.size()));
				if (n % 100 == 0)
					save(file, prints);
			});
		} finally {
			if (!todo.isEmpty())
				save(file, prints);
		}
		var wanted = new TreeMap<>(prints);
		wanted.keySet().retainAll(slides.keySet());
		return wanted;
	}

	private static synchronized void save(Path file, Map<String, SlidePrint> prints) {
		try {
			var temp = Files.createTempFile(file.getParent(), ".prints", ".tmp");
			Files.writeString(temp, new Gson().toJson(new TreeMap<>(prints)));
			Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
		} catch (IOException e) {
			logger.warn("Could not save {}", file, e);
		}
	}

	/**
	 * @param slides the slides to look through, by name
	 * @param wider compare pairs that look less alike too
	 * @return every pair compared, now or before
	 */
	static List<Result> find(Path reviews, Map<String, Path> slides, boolean wider, BooleanSupplier cancelled,
			Consumer<String> progress) throws IOException {
		var prints = describe(reviews, slides, cancelled, progress);
		var results = read(reviews);
		var have = results.stream().map(r -> r.slide() + "," + r.other()).collect(java.util.stream.Collectors.toSet());
		var todo = shortlist(prints, wider).stream().filter(p -> !have.contains(p.slide() + "," + p.other())).toList();

		var file = reviews.resolve(RESULTS);
		if (!Files.exists(file))
			Files.writeString(file, HEADER + "\n");
		var done = new AtomicInteger();
		progress.accept(String.format("Comparing %,d pairs that look alike", todo.size()));
		inParallel(3, todo, cancelled, pair -> {
			var result = compare(pair, slides.get(pair.slide()), slides.get(pair.other()), cancelled);
			if (result == null)
				return;
			synchronized (results) {
				results.add(result);
				try {
					Files.writeString(file, line(result) + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
				} catch (IOException e) {
					logger.warn("Could not save a result", e);
				}
			}
			progress.accept(String.format("Comparing pairs that look alike: %,d of %,d", done.incrementAndGet(), todo.size()));
		});
		return results;
	}

	/** Null if cancelled or a slide can't be read; then it is tried again next time. */
	private static Result compare(Pair pair, Path first, Path second, BooleanSupplier cancelled) {
		try (var a = open(first); var b = open(second)) {
			SlideAlignment alignment = null;
			String failure = null;
			try {
				alignment = SlideAlignment.find(a, b, cancelled, text -> {});
			} catch (InterruptedIOException e) {
				throw e;
			} catch (IOException e) {
				failure = e.getMessage();
			}
			var summary = SlideSummary.compute(a, b, alignment, failure, cancelled, text -> {});
			return new Result(pair.slide(), pair.other(), summary.score, summary.verdict, pair.unlikeness());
		} catch (InterruptedIOException e) {
			return null;
		} catch (Exception e) {
			logger.warn("Could not compare {} and {}", pair.slide(), pair.other(), e);
			return null;
		}
	}

	private static ImageServer<BufferedImage> open(Path slide) throws IOException {
		return ImageServerProvider.buildServer(slide.toUri().toString(), BufferedImage.class);
	}

	private static <T> void inParallel(int threads, List<T> items, BooleanSupplier cancelled, Consumer<T> work)
			throws InterruptedIOException {
		var pool = Executors.newFixedThreadPool(threads, r -> {
			var thread = new Thread(r, "tile-review-duplicates");
			thread.setDaemon(true);
			return thread;
		});
		try {
			var futures = new ArrayList<Future<?>>();
			for (var item : items) {
				futures.add(pool.submit(() -> {
					if (!cancelled.getAsBoolean())
						work.accept(item);
				}));
			}
			for (var future : futures) {
				try {
					future.get();
				} catch (ExecutionException e) {
					logger.warn("Could not look for duplicates", e.getCause());
				}
			}
			if (cancelled.getAsBoolean())
				throw new InterruptedIOException("Cancelled");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new InterruptedIOException("Cancelled");
		} finally {
			pool.shutdownNow();
		}
	}

}
