package qupath.lib.extension.tilereview;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * Copies an Aperio slide (.svs) without anything that could say whose it is: the label and overview photos, and the
 * file names and user names in its description. The tissue's layers are copied as they are, without recompressing.
 * <p>
 * Only what is listed here is copied, so anything unexpected in a file is left behind.
 */
class SlideStripper {

	private static final int DESCRIPTION = 270;
	private static final int TILE_WIDTH = 322;
	private static final int TILE_OFFSETS = 324;
	private static final int TILE_COUNTS = 325;

	/** The tags of a layer that are kept: what is needed to read its pixels and their size and colours. */
	private static final Set<Integer> TAGS = Set.of(254, 256, 257, 258, 259, 262, DESCRIPTION, 277, 282, 283, 284,
			296, 317, TILE_WIDTH, 323, TILE_OFFSETS, TILE_COUNTS, 339, 347, 530, 531, 532, 32997, 34675);
	/** The scan details of the description that are kept. */
	private static final Set<String> DETAILS = Set.of("AppMag", "MPP", "ScanScope ID", "Date", "Time", "Time Zone");

	private static final int ASCII = 2;
	private static final int LONG8 = 16;

	private record Tag(int id, int type, long count, byte[] data) {}

	/** Whether this kind of slide can be copied without the extras. */
	static boolean canStrip(Path slide) {
		return slide.getFileName().toString().toLowerCase().endsWith(".svs");
	}

	/** The description with only the scan details that are kept. */
	static String clean(String description) {
		var parts = description.replace("\0", "").split("\\|");
		var rest = Arrays.stream(parts).skip(1)
				.filter(p -> DETAILS.contains(p.split("=", 2)[0].strip()))
				.map(p -> "|" + p)
				.collect(Collectors.joining());
		return parts[0] + rest;
	}

	/**
	 * @param to replaced only once the copy is complete
	 */
	static void copy(Path from, Path to, BooleanSupplier cancelled) throws IOException {
		var part = to.resolveSibling(to.getFileName() + ".part");
		try (var in = FileChannel.open(from, StandardOpenOption.READ)) {
			var header = read(in, 0, 8);
			var order = header.get(0) == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
			header.order(order);
			int magic = header.getShort(2);
			if (magic != 42 && magic != 43)
				throw new IOException(from.getFileName() + " is not a TIFF file");
			boolean big = magic == 43;
			long next = big ? read(in, 8, 8).order(order).getLong(0) : header.getInt(4) & 0xFFFFFFFFL;

			var layers = new ArrayList<Map<Integer, Tag>>();
			while (next != 0) {
				var tags = new LinkedHashMap<Integer, Tag>();
				next = readDirectory(in, order, big, next, tags);
				// The photos of the label and the glass are not tiled
				if (tags.containsKey(TILE_WIDTH))
					layers.add(tags);
				if (layers.size() > 64)
					throw new IOException(from.getFileName() + " has too many layers");
			}
			if (layers.isEmpty() || !description(layers.getFirst()).startsWith("Aperio"))
				throw new IOException(from.getFileName() + " is not an Aperio slide");

			try (var out = FileChannel.open(part, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
					StandardOpenOption.TRUNCATE_EXISTING)) {
				write(in, out, order, layers, cancelled);
			}
			Files.move(part, to, StandardCopyOption.REPLACE_EXISTING);
		} finally {
			Files.deleteIfExists(part);
		}
	}

	private static String description(Map<Integer, Tag> tags) {
		var tag = tags.get(DESCRIPTION);
		return tag == null ? "" : new String(tag.data(), StandardCharsets.ISO_8859_1);
	}

	private static long readDirectory(FileChannel in, ByteOrder order, boolean big, long at, Map<Integer, Tag> tags)
			throws IOException {
		int countSize = big ? 8 : 2, entrySize = big ? 20 : 12, valueSize = big ? 8 : 4;
		var start = read(in, at, countSize).order(order);
		long n = big ? start.getLong(0) : start.getShort(0) & 0xFFFF;
		if (n > 1000)
			throw new IOException("Not a readable TIFF file");
		var entries = read(in, at + countSize, (int)n * entrySize + valueSize).order(order);
		for (int i = 0; i < n; i++) {
			int p = i * entrySize;
			int id = entries.getShort(p) & 0xFFFF;
			int type = entries.getShort(p + 2) & 0xFFFF;
			long count = big ? entries.getLong(p + 4) : entries.getInt(p + 4) & 0xFFFFFFFFL;
			if (!TAGS.contains(id))
				continue;
			long length = count * size(type);
			if (length > 100_000_000)
				throw new IOException("Not a readable TIFF file");
			int valueAt = p + (big ? 12 : 8);
			byte[] data = new byte[(int)length];
			if (length <= valueSize) {
				entries.get(valueAt, data);
			} else {
				long offset = big ? entries.getLong(valueAt) : entries.getInt(valueAt) & 0xFFFFFFFFL;
				read(in, offset, (int)length).get(data);
			}
			tags.put(id, new Tag(id, type, count, data));
		}
		int p = (int)n * entrySize;
		return big ? entries.getLong(p) : entries.getInt(p) & 0xFFFFFFFFL;
	}

	private static int size(int type) {
		return switch (type) {
			case 1, 2, 6, 7 -> 1;
			case 3, 8 -> 2;
			case 4, 9, 11, 13 -> 4;
			default -> 8;
		};
	}

	private static long[] numbers(Tag tag, ByteOrder order) {
		var data = ByteBuffer.wrap(tag.data()).order(order);
		var values = new long[(int)tag.count()];
		for (int i = 0; i < values.length; i++) {
			values[i] = switch (size(tag.type())) {
				case 2 -> data.getShort() & 0xFFFF;
				case 4 -> data.getInt() & 0xFFFFFFFFL;
				default -> data.getLong();
			};
		}
		return values;
	}

	private static Tag longs(int id, long[] values, ByteOrder order) {
		var data = ByteBuffer.allocate(8 * values.length).order(order);
		for (long v : values)
			data.putLong(v);
		return new Tag(id, LONG8, values.length, data.array());
	}

	/** Write the layers as a BigTIFF in the same byte order, so that values can be copied as they are. */
	private static void write(FileChannel in, FileChannel out, ByteOrder order, List<Map<Integer, Tag>> layers,
			BooleanSupplier cancelled) throws IOException {
		var header = ByteBuffer.allocate(16).order(order);
		header.put(0, (byte)(order == ByteOrder.LITTLE_ENDIAN ? 'I' : 'M'));
		header.put(1, header.get(0));
		header.putShort(2, (short)43).putShort(4, (short)8);
		write(out, header);
		// Where to put the position of the next directory
		long link = 8;
		var tiles = new Copier(in, out);

		for (int i = 0; i < layers.size(); i++) {
			var tags = layers.get(i);
			var offsets = numbers(tags.get(TILE_OFFSETS), order);
			var counts = numbers(tags.get(TILE_COUNTS), order);
			var moved = new long[offsets.length];
			for (int t = 0; t < offsets.length; t++) {
				if (t % 1000 == 0 && cancelled.getAsBoolean())
					throw new InterruptedIOException("Cancelled");
				moved[t] = counts[t] == 0 ? 0 : tiles.position();
				tiles.copy(offsets[t], (int)counts[t]);
			}
			tiles.flush();

			var kept = new ArrayList<Tag>();
			for (var tag : tags.values()) {
				if (tag.id() == TILE_OFFSETS) {
					kept.add(longs(TILE_OFFSETS, moved, order));
				} else if (tag.id() == DESCRIPTION) {
					// The first layer has the scan details; the others only say their size
					var text = clean(new String(tag.data(), StandardCharsets.ISO_8859_1));
					if (i > 0)
						text = text.split("\\|", 2)[0];
					var bytes = (text + "\0").getBytes(StandardCharsets.ISO_8859_1);
					kept.add(new Tag(DESCRIPTION, ASCII, bytes.length, bytes));
				} else {
					kept.add(tag);
				}
			}
			kept.sort((a, b) -> Integer.compare(a.id(), b.id()));

			var directory = ByteBuffer.allocate(8 + 20 * kept.size() + 8).order(order);
			directory.putLong(kept.size());
			for (var tag : kept) {
				directory.putShort((short)tag.id()).putShort((short)tag.type()).putLong(tag.count());
				if (tag.data().length <= 8) {
					directory.put(Arrays.copyOf(tag.data(), 8));
				} else {
					align(out);
					directory.putLong(out.position());
					write(out, ByteBuffer.wrap(tag.data()));
				}
			}
			directory.putLong(0).flip();
			align(out);
			long start = out.position();
			write(out, directory);
			var pointer = ByteBuffer.allocate(8).order(order).putLong(0, start);
			while (pointer.hasRemaining())
				out.write(pointer, link + pointer.position());
			link = start + 8 + 20L * kept.size();
		}
	}

	private static void align(FileChannel out) throws IOException {
		if (out.position() % 2 != 0)
			write(out, ByteBuffer.allocate(1));
	}

	private static void write(FileChannel out, ByteBuffer data) throws IOException {
		while (data.hasRemaining())
			out.write(data);
	}

	/**
	 * Copies pieces of one file to the end of another, reading and writing in large blocks: a slide has too many
	 * tiles to ask a network drive for one at a time.
	 */
	private static class Copier {

		private static final int BLOCK = 8 << 20;

		private final FileChannel in;
		private final FileChannel out;
		private final ByteBuffer read = ByteBuffer.allocateDirect(BLOCK).limit(0);
		private final ByteBuffer write = ByteBuffer.allocateDirect(BLOCK);
		/** Where in the file the block that was read starts. */
		private long readAt;

		Copier(FileChannel in, FileChannel out) {
			this.in = in;
			this.out = out;
		}

		/** Where the next piece will be written. */
		long position() throws IOException {
			return out.position() + write.position();
		}

		void copy(long from, int length) throws IOException {
			while (length > 0) {
				if (from < readAt || from >= readAt + read.limit()) {
					read.clear();
					readAt = from;
					while (read.hasRemaining() && in.read(read, readAt + read.position()) >= 0) {
						// Until the block is full or the file ends
					}
					read.flip();
					if (!read.hasRemaining())
						throw new IOException("The slide is cut off");
				}
				int start = (int)(from - readAt);
				if (!write.hasRemaining())
					flush();
				int n = Math.min(Math.min(length, read.limit() - start), write.remaining());
				write.put(write.position(), read, start, n).position(write.position() + n);
				from += n;
				length -= n;
			}
		}

		void flush() throws IOException {
			write.flip();
			SlideStripper.write(out, write);
			write.clear();
		}
	}

	private static ByteBuffer read(FileChannel in, long at, int length) throws IOException {
		var data = ByteBuffer.allocate(length);
		while (data.hasRemaining()) {
			if (in.read(data, at + data.position()) < 0)
				throw new IOException("The slide is cut off");
		}
		return data.flip();
	}

}
