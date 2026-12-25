package qupath.lib.extension.tilereview;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipFile;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

/**
 * Every slide with what is known about it: the slides in the slides folder, and those with a folder in the reviews
 * folder.
 */
class SlideList {

	private static final Logger logger = LoggerFactory.getLogger(SlideList.class);

	/** Which patient each slide is of: a table with the columns slide_id and patient_id, and maybe hospital. */
	static final String PATIENTS = "patients.csv";

	private static final List<String> EXTENSIONS = List.of(".svs", ".ndpi", ".mrxs", ".scn", ".tif", ".tiff", ".czi");

	/**
	 * @param patient empty if not known
	 * @param file the slide, or null if it isn't in the slides folder
	 * @param reviewed whether there is a review
	 * @param kept tiles the review kept, or null
	 * @param checked tiles with marks the user drew or confirmed
	 * @param listed tiles of this slide on the to-check list
	 * @param left listed tiles still to check
	 * @param flags the types of the issues noted
	 */
	record Entry(String name, String patient, Path file, boolean reviewed, Integer kept, int checked, int listed,
			int left, List<String> flags) {}

	/** @param slides the folder with the slides, or null */
	static List<Entry> read(Path reviews, Path slides) throws IOException {
		var files = new TreeMap<String, Path>();
		if (slides != null && Files.isDirectory(slides)) {
			try (var found = Files.newDirectoryStream(slides)) {
				for (var file : found) {
					var name = file.getFileName().toString();
					int dot = name.lastIndexOf('.');
					if (dot > 0 && EXTENSIONS.contains(name.substring(dot).toLowerCase(Locale.ROOT)))
						files.put(name.substring(0, dot), file);
				}
			}
		}
		var names = new TreeMap<String, Path>(files);
		if (Files.isDirectory(reviews)) {
			try (var folders = Files.newDirectoryStream(reviews, Files::isDirectory)) {
				for (var folder : folders) {
					if (SlideFolder.hasReview(folder) || Files.exists(folder.resolve(Flags.NOTES)))
						names.putIfAbsent(folder.getFileName().toString(), null);
				}
			}
		}

		TodoList todo = null;
		try {
			todo = TodoList.read(reviews);
		} catch (IOException e) {
			logger.warn("Could not read the to-do list", e);
		}
		var patients = patients(reviews.resolve(PATIENTS));

		var entries = new ArrayList<Entry>();
		for (var name : names.keySet()) {
			var folder = reviews.resolve(name);
			boolean reviewed = SlideFolder.hasReview(folder);
			Integer kept = null;
			int checked = 0;
			List<String> flags = List.of();
			// One slide that can't be read shouldn't hide the others
			try {
				if (reviewed)
					kept = kept(folder);
				checked = (int)new SlideFolder.Marks(SlideFolder.marks(reviews, name)).names().stream()
						.filter(n -> n.endsWith(".png")).count();
				flags = Flags.noted(reviews, name);
			} catch (IOException | RuntimeException e) {
				logger.warn("Could not read all about {}", name, e);
			}
			entries.add(new Entry(name, patients.getOrDefault(Flags.shortName(name), patients.getOrDefault(name, "")),
					files.containsKey(name) ? files.get(name) : own(folder, name), reviewed, kept, checked, todo == null ? 0 : todo.listed(name),
					todo == null ? 0 : todo.left(name), flags));
		}
		return entries;
	}

	/** A file's name without its extension. */
	static String stem(Path file) {
		var name = file.getFileName().toString();
		int dot = name.lastIndexOf('.');
		return dot > 0 ? name.substring(0, dot) : name;
	}

	/** The slide files in a folder, in the order of their names. */
	static List<Path> slideFiles(Path folder) throws IOException {
		if (folder == null || !Files.isDirectory(folder))
			return List.of();
		try (var files = Files.list(folder)) {
			return files.filter(f -> {
				var name = f.getFileName().toString();
				int dot = name.lastIndexOf('.');
				return dot > 0 && EXTENSIONS.contains(name.substring(dot).toLowerCase(Locale.ROOT));
			}).sorted().toList();
		}
	}

	/** The slide in its own folder, as in an exported dataset, or null. */
	static Path own(Path folder, String name) {
		return EXTENSIONS.stream().map(e -> folder.resolve(name + e)).filter(Files::isRegularFile).findFirst()
				.orElse(null);
	}

	private static int kept(Path folder) throws IOException {
		var manifest = folder.resolve("manifest.json");
		String text;
		if (Files.exists(manifest)) {
			text = Files.readString(manifest);
		} else {
			try (var zip = new ZipFile(folder.resolve(SlideFolder.TILING).toFile());
					var stream = zip.getInputStream(zip.getEntry("manifest.json"))) {
				text = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
			}
		}
		var counts = new Gson().fromJson(text, JsonObject.class).getAsJsonObject("counts");
		return counts.has(Corrections.KEPT) ? counts.get(Corrections.KEPT).getAsInt() : 0;
	}

	/** The patient of each slide, by the slide's name with or without a dataset's prefix. */
	private static Map<String, String> patients(Path table) {
		var patients = new HashMap<String, String>();
		if (!Files.isRegularFile(table))
			return patients;
		try {
			var lines = Files.readAllLines(table);
			var header = Arrays.asList(lines.getFirst().replace("\uFEFF", "").strip().split(","));
			int slide = header.indexOf("slide_id");
			int patient = header.indexOf("patient_id");
			int hospital = header.indexOf("hospital");
			if (slide < 0 || patient < 0)
				return patients;
			for (var line : lines.subList(1, lines.size())) {
				var cells = line.split(",", -1);
				if (cells.length <= Math.max(slide, Math.max(patient, hospital)))
					continue;
				var text = (hospital < 0 ? "" : cells[hospital].strip() + " ") + cells[patient].strip();
				patients.put(cells[slide].strip(), text);
				patients.put(Flags.shortName(cells[slide].strip()), text);
			}
		} catch (IOException | RuntimeException e) {
			logger.warn("Could not read {}", table, e);
		}
		return patients;
	}

}
