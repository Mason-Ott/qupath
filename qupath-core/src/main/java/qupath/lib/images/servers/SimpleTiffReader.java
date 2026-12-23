/*-
 * #%L
 * This file is part of QuPath.
 * %%
 * Copyright (C) 2018 - 2026 QuPath developers, The University of Edinburgh
 * %%
 * QuPath is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 * 
 * QuPath is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public License 
 * along with QuPath.  If not, see <https://www.gnu.org/licenses/>.
 * #L%
 */

package qupath.lib.images.servers;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Reads basic information about the images in a TIFF or BigTIFF file, without reading the location of the tiles.
 */
class SimpleTiffReader {

	private static final int WIDTH = 256;
	private static final int HEIGHT = 257;
	private static final int BITS_PER_SAMPLE = 258;
	private static final int DESCRIPTION = 270;
	private static final int SAMPLES_PER_PIXEL = 277;

	private static final int MAX_TAGS = 10_000;
	private static final int MAX_VALUE_BYTES = 10_000_000;

	private final RandomAccessFile file;
	private final ByteOrder order;
	private final boolean isBigTiff;

	/**
	 * The information about one image.
	 */
	record TiffImage(long width, long height, int nSamples, int[] bitsPerSample, String description) {

		boolean maybeRGB() {
			if (nSamples < 3 || nSamples > 4)
				return false;
			for (int bits : bitsPerSample) {
				if (bits != 8)
					return false;
			}
			return true;
		}

	}

	private SimpleTiffReader(RandomAccessFile file, ByteOrder order, boolean isBigTiff) {
		this.file = file;
		this.order = order;
		this.isBigTiff = isBigTiff;
	}

	/**
	 * Read the information about all images in the main list of the file.
	 * @param path the file
	 * @param maxImages the maximum number of images to read
	 * @throws IOException if the file can't be read, or isn't a valid TIFF
	 */
	static List<TiffImage> readImages(File path, int maxImages) throws IOException {
		try (var file = new RandomAccessFile(path, "r")) {
			var header = new byte[16];
			file.readFully(header);
			ByteOrder order;
			if (header[0] == 'I' && header[1] == 'I')
				order = ByteOrder.LITTLE_ENDIAN;
			else if (header[0] == 'M' && header[1] == 'M')
				order = ByteOrder.BIG_ENDIAN;
			else
				throw new IOException("Not a TIFF file");
			var buffer = ByteBuffer.wrap(header).order(order);
			int version = buffer.getShort(2);
			if (version != 42 && version != 43)
				throw new IOException("Not a TIFF file");
			var reader = new SimpleTiffReader(file, order, version == 43);
			long offset = version == 43 ? buffer.getLong(8) : Integer.toUnsignedLong(buffer.getInt(4));
			var images = new ArrayList<TiffImage>();
			var visited = new HashSet<Long>();
			while (offset != 0 && images.size() < maxImages) {
				if (!visited.add(offset))
					throw new IOException("The images refer to each other in a loop");
				offset = reader.readImage(offset, images);
			}
			return images;
		}
	}

	private ByteBuffer read(long offset, int nBytes) throws IOException {
		var bytes = new byte[nBytes];
		file.seek(offset);
		file.readFully(bytes);
		return ByteBuffer.wrap(bytes).order(order);
	}

	/** Add the image at the offset to the list, and return the offset of the next one. */
	private long readImage(long offset, List<TiffImage> images) throws IOException {
		int countSize = isBigTiff ? 8 : 2;
		int tagSize = isBigTiff ? 20 : 12;
		var count = read(offset, countSize);
		long nTags = isBigTiff ? count.getLong() : Short.toUnsignedInt(count.getShort());
		if (nTags < 0 || nTags > MAX_TAGS)
			throw new IOException("Unexpected number of tags: " + nTags);
		var tags = read(offset + countSize, (int)nTags * tagSize + (isBigTiff ? 8 : 4));
		long width = -1;
		long height = -1;
		int nSamples = 1;
		int[] bits = {1};
		String description = null;
		for (int i = 0; i < nTags; i++) {
			int start = i * tagSize;
			switch (Short.toUnsignedInt(tags.getShort(start))) {
				case WIDTH -> width = readNumbers(tags, start)[0];
				case HEIGHT -> height = readNumbers(tags, start)[0];
				case SAMPLES_PER_PIXEL -> nSamples = (int)readNumbers(tags, start)[0];
				case BITS_PER_SAMPLE -> {
					var values = readNumbers(tags, start);
					bits = new int[values.length];
					for (int k = 0; k < bits.length; k++)
						bits[k] = (int)values[k];
				}
				case DESCRIPTION -> description = readText(tags, start);
				default -> {}
			}
		}
		if (width <= 0 || height <= 0)
			throw new IOException("Image without a size");
		images.add(new TiffImage(width, height, nSamples, bits, description));
		int end = (int)nTags * tagSize;
		return isBigTiff ? tags.getLong(end) : Integer.toUnsignedLong(tags.getInt(end));
	}

	private long[] readNumbers(ByteBuffer tags, int start) throws IOException {
		int type = Short.toUnsignedInt(tags.getShort(start + 2));
		int size = switch (type) {
			case 3 -> 2;
			case 4 -> 4;
			case 16 -> 8;
			default -> throw new IOException("Unexpected type of tag: " + type);
		};
		var values = readValues(tags, start, size);
		var numbers = new long[values.remaining() / size];
		if (numbers.length == 0)
			throw new IOException("Empty tag");
		for (int i = 0; i < numbers.length; i++) {
			numbers[i] = switch (size) {
				case 2 -> Short.toUnsignedLong(values.getShort());
				case 4 -> Integer.toUnsignedLong(values.getInt());
				default -> values.getLong();
			};
		}
		return numbers;
	}

	private String readText(ByteBuffer tags, int start) throws IOException {
		var values = readValues(tags, start, 1);
		int n = 0;
		while (n < values.remaining() && values.get(n) != 0)
			n++;
		return new String(values.array(), values.arrayOffset() + values.position(), n, StandardCharsets.UTF_8);
	}

	/** The values of a tag, which are either within the tag itself or somewhere else in the file. */
	private ByteBuffer readValues(ByteBuffer tags, int start, int size) throws IOException {
		long n = isBigTiff ? tags.getLong(start + 4) : Integer.toUnsignedLong(tags.getInt(start + 4));
		if (n < 0 || n > MAX_VALUE_BYTES / size)
			throw new IOException("Unexpected number of values: " + n);
		int nBytes = (int)n * size;
		int valueStart = start + (isBigTiff ? 12 : 8);
		if (nBytes <= (isBigTiff ? 8 : 4))
			return tags.slice(valueStart, nBytes).order(order);
		return read(isBigTiff ? tags.getLong(valueStart) : Integer.toUnsignedLong(tags.getInt(valueStart)), nBytes);
	}

}
