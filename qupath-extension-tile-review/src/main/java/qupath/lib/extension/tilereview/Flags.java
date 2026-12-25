package qupath.lib.extension.tilereview;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Issues found with slides. Each is written to {@value #NOTES} in the slide's folder, and under its type's heading in
 * one list of all issues by type, if there is such a list.
 */
class Flags {

	static final String NOTES = "notes.md";
	/** The list of issues by type that is looked for beside the reviews. */
	static final String LIST = "ISSUES_BY_TYPE.md";

	private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
	/** A dataset's prefix before the slide's code, as in ABC_A0002, which the list leaves out. */
	private static final Pattern PREFIX = Pattern.compile("^[A-Za-z]+_(?=[A-Z]\\d{4}$)");

	/** Offered if there is no list to take the types from. */
	private static final List<String> TYPES = List.of("Duplicate", "Wrong stain (not H&E)", "Not the expected tissue",
			"Out of focus", "Pen covering much of the tissue", "File problems", "Other");

	/**
	 * @param note may be empty
	 * @param other the name of a second slide the issue is about, or empty
	 * @param picture a picture of the view as PNG, or null
	 */
	record Flag(String type, String note, String other, byte[] picture) {}

	/** The list to add to: the chosen file, or else {@value #LIST} in or beside the reviews folder, or null. */
	static Path list(Path reviews, String chosen) {
		if (chosen != null && !chosen.isBlank())
			return Path.of(chosen);
		var candidates = new ArrayList<Path>();
		candidates.add(reviews.resolve(LIST));
		if (reviews.getParent() != null)
			candidates.add(reviews.getParent().resolve(LIST));
		return candidates.stream().filter(Files::isRegularFile).findFirst().orElse(null);
	}

	/** The types to choose from: the list's headings. */
	static List<String> types(Path list) throws IOException {
		if (list == null || !Files.isRegularFile(list))
			return TYPES;
		var types = Files.readAllLines(list).stream().filter(l -> l.startsWith("## "))
				.map(l -> l.substring(3).strip()).toList();
		return types.isEmpty() ? TYPES : types;
	}

	/** The types of the issues noted for a slide, each once. */
	static List<String> noted(Path reviews, String slide) throws IOException {
		var notes = reviews.resolve(slide).resolve(NOTES);
		if (!Files.exists(notes))
			return List.of();
		return Files.readAllLines(notes).stream().filter(l -> l.startsWith("## "))
				.map(l -> l.substring(3).replaceFirst(" \\([^()]*\\)$", "").strip()).distinct().toList();
	}

	static String shortName(String slide) {
		return PREFIX.matcher(slide).replaceFirst("");
	}

	/**
	 * Write an issue down.
	 *
	 * @param slide the slide's name without extension
	 * @param list the list to add to, or null for the slide's notes only
	 */
	static void add(Path reviews, String slide, Flag flag, Path list, LocalDateTime when) throws IOException {
		var folder = Files.createDirectories(reviews.resolve(slide));
		String picture = null;
		if (flag.picture() != null) {
			picture = "pictures/" + TIME.format(when) + ".png";
			Files.createDirectories(folder.resolve("pictures"));
			Files.write(folder.resolve(picture), flag.picture());
		}

		var details = new ArrayList<String>();
		flag.note().lines().map(String::strip).filter(l -> !l.isEmpty()).forEach(details::add);
		if (!flag.other().isBlank())
			details.add("Other slide: " + shortName(flag.other().strip()));

		var notes = folder.resolve(NOTES);
		var text = new StringBuilder(Files.exists(notes) ? Files.readString(notes) : "# " + slide + "\n");
		text.append("\n## ").append(flag.type()).append(" (").append(DATE.format(when)).append(")\n\n");
		for (var line : details)
			text.append("- ").append(line).append('\n');
		if (picture != null)
			text.append("\n![The view when flagged](").append(picture).append(")\n");
		write(notes, text.toString());

		if (list == null)
			return;
		var entry = new ArrayList<String>();
		var names = shortName(slide) + (flag.other().isBlank() ? "" : " and " + shortName(flag.other().strip()));
		entry.add("- " + names + " (flagged " + DATE.format(when) + ")");
		for (var line : details) {
			if (!line.startsWith("Other slide: "))
				entry.add("  - " + line);
		}
		if (picture != null)
			entry.add("  - Picture: " + slide + "/" + picture);
		addToList(list, flag.type(), entry);
	}

	/** Add lines at the end of a heading's section, keeping the list as it was in a .bak file. */
	private static void addToList(Path list, String type, List<String> entry) throws IOException {
		var lines = new ArrayList<String>();
		if (Files.exists(list)) {
			lines.addAll(Files.readAllLines(list, StandardCharsets.UTF_8));
			Files.copy(list, list.resolveSibling(list.getFileName() + ".bak"), StandardCopyOption.REPLACE_EXISTING);
		} else {
			lines.add("# Slide issues by type");
		}
		int at = lines.indexOf("## " + type);
		if (at < 0) {
			lines.add("");
			lines.add("## " + type);
			lines.add("");
			lines.addAll(entry);
		} else {
			int end = at + 1;
			while (end < lines.size() && !lines.get(end).startsWith("## "))
				end++;
			int last = end;
			while (last > at + 1 && lines.get(last - 1).isBlank())
				last--;
			var added = new ArrayList<String>();
			if (last == at + 1)
				added.add("");
			added.addAll(entry);
			lines.addAll(last, added);
		}
		write(list, String.join("\n", lines) + "\n");
	}

	private static void write(Path file, String text) throws IOException {
		var temp = Files.createTempFile(file.toAbsolutePath().getParent(), ".notes", ".tmp");
		try {
			// A new temporary file is only for its owner: keep who could read the file before
			if (Files.exists(file)) {
				Files.copy(file, temp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
			}
			Files.writeString(temp, text);
			Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
		} finally {
			Files.deleteIfExists(temp);
		}
	}

}
