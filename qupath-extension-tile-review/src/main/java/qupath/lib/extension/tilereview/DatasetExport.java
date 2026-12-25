package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServerProvider;
import qupath.lib.images.servers.ImageServers;
import qupath.lib.projects.ProjectIO;
import qupath.lib.projects.Projects;

/**
 * A folder to give to someone else: a QuPath project, and for each chosen slide one folder with the slide, its tiling,
 * the marks and the notes.
 *
 * <pre>
 * project.qpproj
 * slides.csv, README.md, ISSUES_BY_TYPE.md
 * slides/[slide]/[slide].svs, tiling.zip, my-work.zip, notes.md, pictures/
 * slides/patients.csv, to-check.csv
 * </pre>
 *
 * Exporting into the same folder again adds what is missing and leaves marks and notes there as they are, as whoever
 * has the folder may have changed them.
 */
class DatasetExport {

	private static final Logger logger = LoggerFactory.getLogger(DatasetExport.class);

	/** A folder with this file and {@value #SLIDES} is an exported dataset. */
	static final String TABLE = "slides.csv";
	static final String SLIDES = "slides";

	private static final Pattern DATED = Pattern.compile("^## (.*?) \\(([^()]*)\\)$");

	/** @return the folder with the slide folders, if this folder is an exported dataset, or else null */
	static Path slideFolders(Path folder) {
		if (folder == null || !Files.isRegularFile(folder.resolve(TABLE)) || !Files.isDirectory(folder.resolve(SLIDES)))
			return null;
		return folder.resolve(SLIDES);
	}

	/**
	 * @param entries the slides to export
	 * @param issues a list of issues to include as it is, or null to make one from the exported slides' notes
	 * @return what couldn't be exported, one line each
	 */
	static List<String> export(Path reviews, List<SlideList.Entry> entries, Path to, Path issues,
			BooleanSupplier cancelled, Consumer<String> progress) throws IOException {
		var problems = new ArrayList<String>();
		var folders = Files.createDirectories(to.resolve(SLIDES));
		var exported = new ArrayList<Path>();

		int i = 0;
		for (var entry : entries) {
			if (cancelled.getAsBoolean())
				throw new InterruptedIOException("Cancelled");
			var name = entry.name();
			progress.accept(String.format("%,d of %,d: %s", ++i, entries.size(), name));
			var folder = Files.createDirectories(folders.resolve(name));
			try {
				copyWork(reviews, name, folder);
				if (entry.file() == null) {
					problems.add(name + ": the slide isn't in the slides folder");
				} else if (!SlideStripper.canStrip(entry.file())) {
					problems.add(name + ": only .svs slides can be copied without personal details");
				} else {
					var slide = folder.resolve(entry.file().getFileName().toString());
					if (!Files.exists(slide))
						SlideStripper.copy(entry.file(), slide, cancelled);
					exported.add(slide);
				}
			} catch (InterruptedIOException e) {
				throw e;
			} catch (IOException | RuntimeException e) {
				logger.warn("Could not export {}", name, e);
				problems.add(name + ": " + e.getMessage());
			}
		}

		progress.accept("Writing the tables and the project");
		writeTables(reviews, entries, to);
		if (issues != null)
			Files.copy(issues, to.resolve(Flags.LIST), StandardCopyOption.REPLACE_EXISTING);
		else if (!Files.exists(to.resolve(Flags.LIST)))
			writeIssues(entries, to);
		Files.writeString(to.resolve("README.md"), README);
		writeProject(to, exported, problems);
		return problems;
	}

	/** The tiling is replaced; marks, notes and pictures already there are not. */
	private static void copyWork(Path reviews, String name, Path to) throws IOException {
		var from = reviews.resolve(name);
		var tiling = from.resolve(SlideFolder.TILING);
		if (Files.exists(from.resolve("manifest.json"))) {
			for (var file : List.of("manifest.json", "tiles.csv", "overview.png", "final.zip", "masks.zip"))
				Files.copy(from.resolve(file), to.resolve(file), StandardCopyOption.REPLACE_EXISTING);
			SlideFolder.pack(to);
		} else if (Files.exists(tiling)) {
			Files.copy(tiling, to.resolve(SlideFolder.TILING), StandardCopyOption.REPLACE_EXISTING);
		}

		var work = to.resolve(SlideFolder.WORK);
		if (!Files.exists(work)) {
			var marks = new SlideFolder.Marks(SlideFolder.marks(reviews, name));
			var files = new LinkedHashMap<String, byte[]>();
			for (var file : marks.names())
				files.put(file, marks.read(file));
			if (!files.isEmpty())
				SlideFolder.writeZip(work, files);
		}

		var notes = from.resolve(Flags.NOTES);
		if (Files.exists(notes) && !Files.exists(to.resolve(Flags.NOTES)))
			Files.copy(notes, to.resolve(Flags.NOTES));
		var pictures = from.resolve("pictures");
		if (Files.isDirectory(pictures)) {
			var target = Files.createDirectories(to.resolve("pictures"));
			try (var files = Files.newDirectoryStream(pictures)) {
				for (var file : files) {
					var copy = target.resolve(file.getFileName().toString());
					if (!Files.exists(copy))
						Files.copy(file, copy);
				}
			}
		}
	}

	private static void writeTables(Path reviews, List<SlideList.Entry> entries, Path to) throws IOException {
		var table = new StringBuilder("slide,patient,kept_tiles,checked_tiles,flags\n");
		for (var entry : entries) {
			table.append(String.join(",", quote(entry.name()), quote(entry.patient()),
					entry.kept() == null ? "" : entry.kept().toString(), Integer.toString(entry.checked()),
					quote(String.join("; ", entry.flags())))).append('\n');
		}
		Files.writeString(to.resolve(TABLE), table);

		var names = entries.stream().map(SlideList.Entry::name).collect(Collectors.toSet());
		// Without the other columns of the patients' table, such as a diagnosis
		subset(reviews.resolve(SlideList.PATIENTS), to.resolve(SLIDES).resolve(SlideList.PATIENTS), "slide_id", names,
				Set.of("slide_id", "patient_id", "hospital"));
		subset(reviews.resolve(TodoList.FILE), to.resolve(SLIDES).resolve(TodoList.FILE), "slide", names,
				Set.of("slide", "col", "row"));
	}

	private static String quote(String text) {
		return text.contains(",") || text.contains("\"") ? "\"" + text.replace("\"", "\"\"") + "\"" : text;
	}

	/** Copy the rows of a table that are about the exported slides, and only these of its columns. */
	private static void subset(Path from, Path to, String key, Set<String> names, Set<String> columns)
			throws IOException {
		if (!Files.isRegularFile(from))
			return;
		var lines = Files.readAllLines(from, StandardCharsets.UTF_8);
		if (lines.isEmpty())
			return;
		var header = List.of(lines.getFirst().replace("\uFEFF", "").strip().split(","));
		int at = header.indexOf(key);
		if (at < 0)
			return;
		var keep = IntStream.range(0, header.size()).filter(i -> columns.contains(header.get(i))).toArray();
		var shortNames = names.stream().map(Flags::shortName).collect(Collectors.toSet());
		var rows = new ArrayList<String>();
		rows.add(Arrays.stream(keep).mapToObj(header::get).collect(Collectors.joining(",")));
		for (var line : lines.subList(1, lines.size())) {
			var cells = line.split(",", -1);
			if (cells.length == header.size()
					&& (names.contains(cells[at].strip()) || shortNames.contains(cells[at].strip())))
				rows.add(Arrays.stream(keep).mapToObj(i -> cells[i]).collect(Collectors.joining(",")));
		}
		Files.writeString(to, String.join("\n", rows) + "\n");
	}

	private static void writeIssues(List<SlideList.Entry> entries, Path to) throws IOException {
		Map<String, List<String>> types = new LinkedHashMap<>();
		for (var entry : entries) {
			var notes = to.resolve(SLIDES).resolve(entry.name()).resolve(Flags.NOTES);
			if (!Files.exists(notes))
				continue;
			List<String> lines = null;
			for (var line : Files.readAllLines(notes)) {
				var heading = DATED.matcher(line);
				if (heading.matches()) {
					lines = types.computeIfAbsent(heading.group(1), t -> new ArrayList<>());
					lines.add("- " + Flags.shortName(entry.name()) + " (flagged " + heading.group(2) + ")");
				} else if (lines != null && line.startsWith("- ")) {
					lines.add("  " + line);
				}
			}
		}
		var text = new StringBuilder("# Slide issues by type\n");
		types.forEach((type, lines) -> text.append("\n## ").append(type).append("\n\n")
				.append(String.join("\n", lines)).append('\n'));
		Files.writeString(to.resolve(Flags.LIST), text);
	}

	/** A new project with the exported slides. One that is there already only gets the slides it doesn't have. */
	private static void writeProject(Path to, List<Path> slides, List<String> problems) throws IOException {
		// A project can only be saved so that it opens again once this has set up how images are written down
		try {
			Class.forName(ImageServers.class.getName(), true, ImageServers.class.getClassLoader());
		} catch (ClassNotFoundException e) {
			throw new IOException(e);
		}
		var file = to.resolve("project.qpproj");
		var project = Files.exists(file) ? ProjectIO.loadProject(file.toFile(), BufferedImage.class)
				: Projects.createProject(to.toFile(), BufferedImage.class);
		var have = project.getImageList().stream().map(e -> e.getImageName()).collect(Collectors.toSet());
		for (var slide : slides) {
			var name = slide.getFileName().toString();
			if (have.contains(name))
				continue;
			try (var server = ImageServerProvider.buildServer(slide.toUri().toString(), BufferedImage.class)) {
				var entry = project.addImage(server.getBuilder());
				entry.setImageName(name);
				// Set here, so that QuPath doesn't ask for the type of every slide
				var data = new ImageData<>(server, ImageData.ImageType.BRIGHTFIELD_H_E);
				entry.saveImageData(data);
			} catch (Exception e) {
				logger.warn("Could not add {} to the project", name, e);
				problems.add(name + ": not added to the project: " + e.getMessage());
			}
		}
		project.syncChanges();
	}

	private static final String README = """
			# Slide dataset

			**Patient slides: keep this folder private.**

			1. Get QuPath with the Tile review extension, as described where this was shared with you.
			2. In QuPath: File > Project > Open project..., and choose project.qpproj here. If it asks about moved
			   images, accept the new locations.
			3. **Slides** on the toolbar lists them; **Tile review** shows each slide's tiles.

			Your marks and flags are saved in this folder, in each slide's own folder under slides/. The marks as they
			were before are kept in my-work.previous.zip.

			- slides.csv: one line per slide
			- ISSUES_BY_TYPE.md: the issues noted
			- slides/[slide]/: the slide, its tiling (tiling.zip), marks (my-work.zip) and notes (notes.md)

			The slides have had the original file names and other details of who they are from removed.
			""";

}
