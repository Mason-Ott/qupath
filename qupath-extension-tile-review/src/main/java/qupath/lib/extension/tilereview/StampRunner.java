package qupath.lib.extension.tilereview;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import qupath.lib.common.GeneralTools;

/**
 * Runs STAMP's export_tile_review.py for one slide in the background.
 */
class StampRunner {

	private static final Logger logger = LoggerFactory.getLogger(StampRunner.class);

	private static final String SCRIPT = "scripts/export_tile_review.py";
	private static final String SCORE_SCRIPT = "scripts/score_tile_rules.py";
	private static final String DEFAULT_CONFIG = "docs/tile-quality-config.yaml";

	/**
	 * What to run.
	 *
	 * @param stamp the STAMP repository
	 * @param config the preprocessing config
	 * @param stainReference image to use instead of the config's stain reference, or null
	 */
	record Setup(Path stamp, Path config, Path stainReference) {

		/**
		 * Changes with anything that can change a review: the preprocessing code, the config and the stain
		 * reference. A review with another tag is out of date.
		 */
		String tag() throws IOException {
			var files = new ArrayList<Path>();
			try (Stream<Path> code = Files.walk(stamp.resolve("src/stamp/preprocessing"))) {
				code.filter(p -> p.toString().endsWith(".py") || p.toString().endsWith(".json")).sorted().forEach(files::add);
			}
			files.add(stamp.resolve(SCRIPT));
			files.add(config);
			if (stainReference != null)
				files.add(stainReference);
			try {
				var digest = MessageDigest.getInstance("SHA-256");
				for (var file : files) {
					digest.update(file.getFileName().toString().getBytes(StandardCharsets.UTF_8));
					digest.update(Files.readAllBytes(file));
				}
				return HexFormat.of().formatHex(digest.digest(), 0, 8);
			} catch (NoSuchAlgorithmException e) {
				throw new IllegalStateException(e);
			}
		}
	}

	private Process process;
	private volatile boolean cancelled;

	static boolean isStamp(Path folder) {
		return Files.isRegularFile(folder.resolve(SCRIPT)) && Files.isRegularFile(python(folder));
	}

	private static Path python(Path stamp) {
		return stamp.resolve(GeneralTools.isWindows() ? ".venv/Scripts/python.exe" : ".venv/bin/python");
	}

	/** STAMP in one of the likely places: in or next to the home folder's or QuPath's folders. Null if not there. */
	static Path findStamp() {
		var candidates = new ArrayList<Path>();
		for (var start : List.of(Path.of(System.getProperty("user.home")), Path.of("").toAbsolutePath())) {
			candidates.add(start.resolve("STAMP"));
			candidates.add(start.resolveSibling("STAMP"));
			var children = start.toFile().listFiles(File::isDirectory);
			if (children != null)
				Stream.of(children).sorted().forEach(c -> candidates.add(c.toPath().resolve("STAMP")));
		}
		var found = candidates.stream().filter(StampRunner::isStamp).toList();
		// With more than one copy, take one that can also normalise the stain
		return found.stream().filter(StampRunner::hasStainTools).findFirst()
				.orElse(found.isEmpty() ? null : found.getFirst());
	}

	private static boolean hasStainTools(Path stamp) {
		var lib = stamp.resolve(GeneralTools.isWindows() ? ".venv/Lib" : ".venv/lib");
		try (Stream<Path> files = Files.walk(lib, 3)) {
			return files.anyMatch(p -> p.endsWith("site-packages/torchstain"));
		} catch (IOException e) {
			return false;
		}
	}

	private static final Pattern MISSING = Pattern.compile("No module named '([\\w-]+)|needs (torchstain)");

	/**
	 * Say in plain words why STAMP failed.
	 *
	 * @param stamp the STAMP repository that was run
	 * @param output the last lines it wrote
	 */
	static String explain(Path stamp, String output) {
		var missing = MISSING.matcher(output);
		if (missing.find()) {
			var module = missing.group(1) != null ? missing.group(1) : missing.group(2);
			return "STAMP is not fully installed on this computer: \"" + module + "\" is missing.\n\n"
					+ "To install it, run this in " + stamp + ":\n\n"
					+ "uv sync --inexact" + ("torchstain".equals(module) ? " --extra stain" : "") + "\n\n"
					+ "Then make the review again.";
		}
		// STAMP writes "<slide>: failed: <reason>"; otherwise the last line says the most
		var lines = output.strip().split("\n");
		var reason = lines[lines.length - 1];
		for (var line : lines) {
			int start = line.indexOf(": failed: ");
			if (start >= 0)
				reason = line.substring(start + ": failed: ".length());
		}
		return "STAMP could not process this slide:\n" + reason.strip() + "\n\nThe log has more (View > Show log).";
	}

	static Path defaultConfig(Path stamp) {
		return stamp.resolve(DEFAULT_CONFIG);
	}

	/**
	 * Make the review of a slide. Returns when it is finished.
	 *
	 * @param progress gets a short text now and then, on this thread
	 * @return null if it worked or was cancelled, otherwise what went wrong
	 */
	String run(Setup setup, Path slide, Path outDir, String tag, Consumer<String> progress) throws IOException {
		var command = new ArrayList<>(List.of(python(setup.stamp()).toString(), "-u",
				setup.stamp().resolve(SCRIPT).toString(), "--config", setup.config().toString(),
				"--out-dir", outDir.toString(), "--tag", tag));
		if (setup.stainReference() != null)
			command.addAll(List.of("--stain-reference", setup.stainReference().toString()));
		command.add(slide.toString());
		logger.info("Running {}", String.join(" ", command));
		synchronized (this) {
			if (cancelled)
				return null;
			process = new ProcessBuilder(command).directory(setup.stamp().toFile()).redirectErrorStream(true).start();
		}
		var last = new ArrayDeque<String>();
		try (var reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
			String line;
			while ((line = reader.readLine()) != null) {
				logger.debug(line);
				if (line.startsWith("Finding ") || line.startsWith("Processed "))
					progress.accept(line);
				if (!line.isBlank())
					last.add(line);
				if (last.size() > 6)
					last.remove();
			}
		} catch (IOException e) {
			// Stopping the process closes the stream
			if (!cancelled)
				throw e;
		}
		try {
			int exit = process.waitFor();
			if (exit == 0 || cancelled)
				return null;
			var output = String.join("\n", last);
			logger.warn("STAMP failed:\n{}", output);
			return output;
		} catch (InterruptedException e) {
			cancel();
			Thread.currentThread().interrupt();
			return null;
		}
	}

	/**
	 * Make the review of a slide and put it in its folder in the reviews folder. STAMP writes into a folder of its own
	 * first: it won't write into a slide folder, and a run that is stopped or fails leaves the folder as it was.
	 *
	 * @return null if it worked or was cancelled, otherwise what went wrong
	 */
	String make(Setup setup, Path slide, Path reviews, String tag, Consumer<String> progress) throws IOException {
		var working = Files.createTempDirectory(Files.createDirectories(reviews), ".making-");
		try {
			var error = run(setup, slide, working, tag, progress);
			if (error == null && !isCancelled()) {
				var name = SlideList.stem(slide);
				moveIn(working.resolve(name), reviews.resolve(name));
			}
			return error;
		} finally {
			delete(working);
		}
	}

	/** Move the files STAMP wrote into a slide folder, and pack them. */
	static void moveIn(Path from, Path to) throws IOException {
		Files.createDirectories(to);
		// The manifest last: a folder is taken for a review once it has this
		for (var part : List.of("final.zip", "masks.zip", "overview.png", "tiles.csv", "manifest.json"))
			Files.move(from.resolve(part), to.resolve(part), StandardCopyOption.REPLACE_EXISTING);
		SlideFolder.pack(to);
	}

	private static void delete(Path folder) {
		try (Stream<Path> files = Files.walk(folder)) {
			files.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
		} catch (IOException e) {
			logger.debug("Could not delete {}", folder, e);
		}
	}

	/** The report on how the rules do against the corrections. Takes a few seconds. */
	static String score(Path stamp, Path reviews) throws IOException, InterruptedException {
		var script = stamp.resolve(SCORE_SCRIPT);
		if (!Files.isRegularFile(script))
			return "This STAMP folder has no " + SCORE_SCRIPT + ": pull the latest version.";
		// The script reads loose files, not slide folders
		var copy = Files.createTempDirectory("tile-review-score");
		try {
			SlideFolder.unpackForScoring(reviews, copy);
			var process = new ProcessBuilder(python(stamp).toString(), script.toString(), "--reviews", copy.toString())
					.directory(stamp.toFile()).redirectErrorStream(true).start();
			var text = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
			process.waitFor();
			return text.replace(copy.toString(), reviews.toString());
		} finally {
			delete(copy);
		}
	}

	synchronized void cancel() {
		cancelled = true;
		if (process != null) {
			process.descendants().forEach(ProcessHandle::destroy);
			process.destroy();
		}
	}

	boolean isCancelled() {
		return cancelled;
	}

}
