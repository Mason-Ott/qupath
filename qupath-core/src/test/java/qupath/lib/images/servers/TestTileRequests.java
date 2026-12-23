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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.awt.image.BufferedImage;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import qupath.lib.images.servers.ImageServerBuilder.ServerBuilder;
import qupath.lib.regions.RegionRequest;

/**
 * The tiles that a server calculates should be the same as those found by checking every tile there is.
 */
class TestTileRequests {

	private static class EmptyServer extends AbstractTileableImageServer {

		private final ImageServerMetadata metadata;

		EmptyServer(int width, int height, int tileWidth, int tileHeight, int nZ, int nT, double... downsamples) {
			metadata = new ImageServerMetadata.Builder(EmptyServer.class, "empty", width, height)
					.rgb(true).channels(ImageChannel.getDefaultRGBChannels()).preferredTileSize(tileWidth, tileHeight)
					.sizeZ(nZ).sizeT(nT).levelsFromDownsamples(downsamples).build();
		}

		@Override
		protected BufferedImage readTile(TileRequest tileRequest) {
			return null;
		}

		@Override
		public Collection<URI> getURIs() {
			return List.of();
		}

		@Override
		public String getServerType() {
			return "Empty";
		}

		@Override
		public ImageServerMetadata getOriginalMetadata() {
			return metadata;
		}

		@Override
		protected ServerBuilder<BufferedImage> createServerBuilder() {
			return null;
		}

		@Override
		protected String createID() {
			return "empty";
		}

	}

	@ParameterizedTest
	@CsvSource({"118784,81920,240,240,1,1,32", "9973,7919,256,512,3,2,16", "300,200,512,512,1,1,1", "5001,17,100,100,1,1,3.7"})
	void sameAsCheckingEveryTile(int width, int height, int tileWidth, int tileHeight, int nZ, int nT, double last) throws Exception {
		double[] downsamples = last == 1 ? new double[] {1} : new double[] {1, last / 1.9, last};
		try (var server = new EmptyServer(width, height, tileWidth, tileHeight, nZ, nT, downsamples)) {
			var manager = server.getTileRequestManager();
			var all = new ArrayList<>(TileRequest.getAllTileRequests(server));
			assertEquals(all, new ArrayList<>(manager.getAllTileRequests()));
			for (int level = 0; level < server.nResolutions(); level++) {
				int n = level;
				assertEquals(all.stream().filter(t -> t.getLevel() == n).toList(), new ArrayList<>(manager.getTileRequestsForLevel(level)));
			}
			var random = new Random(1);
			for (int i = 0; i < 60; i++) {
				// Include regions that are partly or completely outside the image
				int x = random.nextInt(width * 2) - width / 2;
				int y = random.nextInt(height * 2) - height / 2;
				int z = random.nextInt(nZ);
				int t = random.nextInt(nT);
				double downsample = 0.5 + random.nextDouble() * last * 1.5;
				var request = RegionRequest.createInstance(server.getPath(), downsample, x, y,
						1 + random.nextInt(width / 4 + 1), 1 + random.nextInt(height / 4 + 1), z, t);
				int level = ServerTools.getPreferredResolutionLevel(server, downsample);
				var expected = all.stream().filter(tile -> tile.getLevel() == level && request.intersects(tile.getRegionRequest())).toList();
				var found = manager.getTileRequests(request);
				assertEquals(expected.size(), found.size());
				assertEquals(new HashSet<>(expected), new HashSet<>(found));
				var tile = manager.getTileRequest(level, x, y, z, t);
				var containing = all.stream().filter(r -> r.getLevel() == level && r.getRegionRequest().contains(x, y, z, t)).toList();
				if (containing.isEmpty())
					assertNull(tile);
				else
					assertEquals(true, containing.contains(tile));
			}
			assertNull(manager.getTileRequest(server.nResolutions(), 0, 0, 0, 0));
		}
	}

}
