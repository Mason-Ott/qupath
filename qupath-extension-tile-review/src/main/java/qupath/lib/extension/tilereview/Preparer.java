package qupath.lib.extension.tilereview;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes the reviews of the slides likely to be opened next, one at a time in the background, so that they are there
 * when opened.
 */
class Preparer {

	private static final Logger logger = LoggerFactory.getLogger(Preparer.class);

	/** Where reviews are made before they are moved into place, so that one that is stopped leaves nothing behind. */
	private static final String WORKING = ".preparing";
	/** Nothing is prepared with less free space than this. */
	private static final long LEAST_FREE = 5_000_000_000L;
	private static final List<String> PARTS = List.of("final.zip", "masks.zip", "overview.png", "tiles.csv",
			// Last: a folder is taken for a review once it has this
			"manifest.json");

	private volatile StampRunner runner;
	private volatile boolean stopped;
	private volatile Path current;

	/** The slide whose review is being made now, or null. */
	Path current() {
		return current;
	}

	/**
	 * The slides to prepare: the first of these that have no review, or an out of date one.
	 *
	 * @param next the slides likely to be opened, the most likely first
	 * @param tag the tag of an up to date review
	 */
	static List<Path> wanted(Path reviews, List<Path> next, String tag, int most) {
		var wanted = new ArrayList<Path>();
		int looked = 0;
		for (var slide : next) {
			// Only the next few: not the next few without a review, which would go on through every slide
			if (looked++ == most)
				break;
			var folder = reviews.resolve(SlideList.stem(slide));
			if (!SlideFolder.hasReview(folder)) {
				wanted.add(slide);
				continue;
			}
			try (var review = new SlideReview(folder)) {
				// Reviews made by hand have no tag, and are left as they are
				if (!review.tag.isEmpty() && !review.tag.equals(tag))
					wanted.add(slide);
			} catch (IOException | RuntimeException e) {
				logger.warn("Could not read {}", folder, e);
			}
		}
		return wanted;
	}

	/**
	 * Make these reviews. Takes long: not for the thread of the user interface.
	 *
	 * @param progress gets the number made so far before each slide
	 * @param made gets each slide whose review is now in place
	 */
	void run(StampRunner.Setup setup, Path reviews, List<Path> slides, String tag, Consumer<Integer> progress,
			Consumer<Path> made) {
		var working = reviews.resolve(WORKING);
		int done = 0;
		for (var slide : slides) {
			if (stopped || reviews.toFile().getUsableSpace() < LEAST_FREE)
				break;
			progress.accept(done);
			current = slide;
			try {
				Files.createDirectories(working);
				runner = new StampRunner();
				if (stopped)
					break;
				var error = runner.run(setup, slide, working, tag, text -> {});
				if (error != null)
					logger.warn("Could not prepare {}: {}", slide, error);
				else if (!stopped) {
					var name = SlideList.stem(slide);
					move(working.resolve(name), reviews.resolve(name));
					made.accept(slide);
				}
			} catch (IOException | RuntimeException e) {
				logger.warn("Could not prepare {}", slide, e);
			} finally {
				current = null;
			}
			done++;
		}
		delete(working);
	}

	private static void move(Path from, Path to) throws IOException {
		Files.createDirectories(to);
		for (var part : PARTS)
			Files.move(from.resolve(part), to.resolve(part), StandardCopyOption.REPLACE_EXISTING);
		SlideFolder.pack(to);
	}

	private static void delete(Path folder) {
		if (!Files.exists(folder))
			return;
		try (Stream<Path> files = Files.walk(folder)) {
			files.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
		} catch (IOException e) {
			logger.debug("Could not delete {}", folder, e);
		}
	}

	void stop() {
		stopped = true;
		var running = runner;
		if (running != null)
			running.cancel();
	}

}
