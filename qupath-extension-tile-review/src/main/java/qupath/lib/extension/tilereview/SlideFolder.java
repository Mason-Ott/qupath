package qupath.lib.extension.tilereview;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Everything about one slide in one folder, inside the reviews folder:
 * <ul>
 * <li>{@value #TILING}: the latest tiling STAMP made, replaced each time it is made again</li>
 * <li>{@value #WORK}: the user's marks, never replaced by a new tiling</li>
 * </ul>
 * STAMP writes a review as five loose files, and marks used to be kept in corrections/[slide]/. Both are still
 * read; {@link #pack(Path)} and {@link #convert(Path)} turn them into the two files.
 */
class SlideFolder {

	static final String TILING = "tiling.zip";
	static final String WORK = "my-work.zip";
	/** The marks as they were before they were last changed, so that a change can be undone. */
	static final String PREVIOUS_WORK = "my-work.previous.zip";

	private static final String MANIFEST = "manifest.json";
	private static final String CORRECTIONS = "corrections";

	/** Whether there is a review in this folder, in either layout. */
	static boolean hasReview(Path folder) {
		return Files.exists(folder.resolve(TILING)) || Files.exists(folder.resolve(MANIFEST));
	}

	/**
	 * Where the marks of a slide are: a zip file, or a folder of the old layout. It need not exist yet.
	 *
	 * @param reviews the reviews folder
	 * @param slide the slide's name without extension
	 */
	static Path marks(Path reviews, String slide) {
		var folder = reviews.resolve(slide);
		var work = folder.resolve(WORK);
		var old = reviews.resolve(CORRECTIONS).resolve(slide);
		if (Files.exists(work))
			return work;
		if (Files.isDirectory(old))
			return old;
		return Files.exists(folder.resolve(TILING)) ? work : old;
	}

	/**
	 * Put the loose files of a review into {@value #TILING}, replacing any there, and remove them. Does nothing if
	 * there are none. The review must not be open.
	 */
	static void pack(Path folder) throws IOException {
		var manifest = folder.resolve(MANIFEST);
		if (!Files.exists(manifest))
			return;
		var temp = Files.createTempFile(folder, ".tiling", ".tmp");
		try {
			try (var out = new ZipOutputStream(Files.newOutputStream(temp))) {
				for (var name : List.of(MANIFEST, "tiles.csv"))
					add(out, name, Files.readAllBytes(folder.resolve(name)), false);
				add(out, "overview.png", Files.readAllBytes(folder.resolve("overview.png")), true);
				copy(out, folder.resolve("final.zip"), "final/");
				copy(out, folder.resolve("masks.zip"), "masks/");
			}
			move(temp, folder.resolve(TILING));
		} finally {
			Files.deleteIfExists(temp);
		}
		// The manifest first: with it gone, the loose files are no longer taken for a review
		for (var name : List.of(MANIFEST, "tiles.csv", "overview.png", "final.zip", "masks.zip"))
			Files.deleteIfExists(folder.resolve(name));
	}

	/**
	 * Turn every review and set of marks of the old layout into slide folders. The old marks are kept, in
	 * corrections-before-converting/.
	 *
	 * @return how many slides were changed
	 */
	static int convert(Path reviews) throws IOException {
		var slides = new LinkedHashMap<String, Path>();
		for (var folder : folders(reviews)) {
			var name = folder.getFileName().toString();
			if (!name.startsWith(CORRECTIONS) && hasReview(folder))
				slides.put(name, folder);
		}
		var backup = reviews.resolve("corrections-before-converting");
		int changed = 0;
		for (var slide : slides.entrySet()) {
			var folder = slide.getValue();
			boolean loose = Files.exists(folder.resolve(MANIFEST));
			var old = reviews.resolve(CORRECTIONS).resolve(slide.getKey());
			boolean marked = Files.isDirectory(old) && !Files.exists(folder.resolve(WORK));
			if (marked) {
				var marks = new LinkedHashMap<String, byte[]>();
				try (var files = Files.newDirectoryStream(old)) {
					for (var file : files) {
						var name = file.getFileName().toString();
						if (Files.isRegularFile(file) && !name.startsWith("."))
							marks.put(name, Files.readAllBytes(file));
					}
				}
				writeZip(folder.resolve(WORK), marks);
				Files.createDirectories(backup);
				Files.move(old, backup.resolve(slide.getKey()));
			}
			pack(folder);
			if (loose || marked)
				changed++;
		}
		return changed;
	}

	/** Write the reviews and marks in the old layout, as STAMP's score_tile_rules.py reads them. */
	static void unpackForScoring(Path reviews, Path to) throws IOException {
		var names = new ArrayList<String>();
		for (var folder : folders(reviews))
			names.add(folder.getFileName().toString());
		var old = reviews.resolve(CORRECTIONS);
		if (Files.isDirectory(old)) {
			for (var folder : folders(old))
				names.add(folder.getFileName().toString());
		}
		for (var name : names.stream().distinct().toList()) {
			var marks = new Marks(marks(reviews, name));
			if (marks.read("corrections.json") == null)
				continue;
			var target = Files.createDirectories(to.resolve(CORRECTIONS).resolve(name));
			for (var file : marks.names())
				Files.write(target.resolve(file), marks.read(file));
			var folder = reviews.resolve(name);
			if (!hasReview(folder))
				continue;
			var review = Files.createDirectories(to.resolve(name));
			if (Files.exists(folder.resolve(MANIFEST))) {
				for (var file : List.of(MANIFEST, "tiles.csv", "masks.zip"))
					Files.copy(folder.resolve(file), review.resolve(file));
			} else {
				try (var zip = new ZipFile(folder.resolve(TILING).toFile())) {
					for (var file : List.of(MANIFEST, "tiles.csv"))
						Files.write(review.resolve(file), read(zip, file));
					try (var out = new ZipOutputStream(Files.newOutputStream(review.resolve("masks.zip")))) {
						for (var entry : zip.stream().filter(e -> e.getName().startsWith("masks/")).toList())
							add(out, entry.getName().substring("masks/".length()), read(zip, entry.getName()), true);
					}
				}
			}
		}
	}

	private static List<Path> folders(Path parent) throws IOException {
		if (!Files.isDirectory(parent))
			return List.of();
		try (var files = Files.list(parent)) {
			return files.filter(Files::isDirectory).sorted().toList();
		}
	}

	private static byte[] read(ZipFile zip, String name) throws IOException {
		var entry = zip.getEntry(name);
		if (entry == null)
			throw new IOException(name + " is missing from " + zip.getName());
		try (InputStream stream = zip.getInputStream(entry)) {
			return stream.readAllBytes();
		}
	}

	private static void copy(ZipOutputStream out, Path from, String prefix) throws IOException {
		try (var zip = new ZipFile(from.toFile())) {
			for (var entry : zip.stream().filter(e -> !e.isDirectory()).toList())
				add(out, prefix + entry.getName(), read(zip, entry.getName()), true);
		}
	}

	/** @param stored true for pictures, which are compressed already */
	private static void add(ZipOutputStream out, String name, byte[] data, boolean stored) throws IOException {
		var entry = new ZipEntry(name);
		if (stored) {
			var crc = new CRC32();
			crc.update(data);
			entry.setMethod(ZipEntry.STORED);
			entry.setSize(data.length);
			entry.setCrc(crc.getValue());
		}
		out.putNextEntry(entry);
		out.write(data);
		out.closeEntry();
	}

	/** Replace a zip file in one step, so that it is never left half written. */
	private static void writeZip(Path file, Map<String, byte[]> entries) throws IOException {
		var temp = Files.createTempFile(file.getParent(), ".work", ".tmp");
		try {
			try (var out = new ZipOutputStream(Files.newOutputStream(temp))) {
				for (var entry : entries.entrySet())
					add(out, entry.getKey(), entry.getValue(), entry.getKey().endsWith(".png"));
			}
			move(temp, file);
		} finally {
			Files.deleteIfExists(temp);
		}
	}

	private static void move(Path from, Path to) throws IOException {
		try {
			Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (FileSystemException e) {
			// Some network drives can't do it in one step
			Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	/** The files of one slide's marks, in a zip file or in a folder of the old layout. */
	static class Marks {

		private final Path path;
		private final boolean zipped;
		private boolean keptPrevious;

		Marks(Path path) {
			this.path = path;
			this.zipped = path.getFileName().toString().endsWith(".zip");
		}

		@Override
		public String toString() {
			return path.toString();
		}

		List<String> names() throws IOException {
			if (!Files.exists(path))
				return List.of();
			if (zipped) {
				try (var zip = new ZipFile(path.toFile())) {
					return zip.stream().map(ZipEntry::getName).toList();
				}
			}
			try (var files = Files.list(path)) {
				return files.filter(Files::isRegularFile).map(f -> f.getFileName().toString())
						.filter(n -> !n.startsWith(".")).toList();
			}
		}

		/** The content of a file, or null if there is none. */
		byte[] read(String name) throws IOException {
			if (zipped) {
				if (!Files.exists(path))
					return null;
				try (var zip = new ZipFile(path.toFile())) {
					return zip.getEntry(name) == null ? null : SlideFolder.read(zip, name);
				}
			}
			var file = path.resolve(name);
			return Files.exists(file) ? Files.readAllBytes(file) : null;
		}

		/** Save a file, or remove it with null. */
		void write(String name, byte[] data) throws IOException {
			if (!zipped) {
				if (data == null) {
					Files.deleteIfExists(path.resolve(name));
				} else {
					Files.createDirectories(path);
					var temp = Files.createTempFile(path, ".mark", ".tmp");
					Files.write(temp, data);
					move(temp, path.resolve(name));
				}
				return;
			}
			var entries = new LinkedHashMap<String, byte[]>();
			for (var existing : names())
				entries.put(existing, read(existing));
			if (data == null) {
				if (entries.remove(name) == null)
					return;
			} else {
				entries.put(name, data);
			}
			// Once per opening of the slide, so it holds what was there before this round of changes
			if (!keptPrevious && Files.exists(path)) {
				Files.copy(path, path.resolveSibling(PREVIOUS_WORK), StandardCopyOption.REPLACE_EXISTING);
				keptPrevious = true;
			}
			Files.createDirectories(path.getParent());
			writeZip(path, entries);
		}
	}

}
