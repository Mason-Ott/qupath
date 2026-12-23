/*-
 * #%L
 * This file is part of QuPath.
 * %%
 * Copyright (C) 2014 - 2016 The Queen's University of Belfast, Northern Ireland
 * Contact: IP Management (ipmanagement@qub.ac.uk)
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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.lib.images.servers.ImageServerBuilder.ServerBuilder;
import qupath.lib.regions.ImageRegion;
import qupath.lib.regions.RegionRequest;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;


/**
 * Abstract implementation of ImageServer providing some common functionality.
 * @param <T> generic type of the image
 */
public abstract class AbstractImageServer<T> implements ImageServer<T> {
	
	private static final Logger logger = LoggerFactory.getLogger(AbstractImageServer.class);
	
	/**
	 * User-defined metadata (e.g. if pixel sizes needed to be set explicitly).
	 */
	private ImageServerMetadata userMetadata;
	
	/**
	 * Cache to use for storing & retrieving tiles.
	 */
	private transient Map<RegionRequest, T> cache;
	
	/**
	 * Cached ServerBuilder, so this doesn't need to be constructed on every request
	 */
	private transient ServerBuilder<T> builder;
	
	/**
	 * Unique ID for this server
	 */
	private String id;
	
	private Class<T> imageClass;
	
	protected AbstractImageServer(Class<T> imageClass) {
		this.imageClass = imageClass;
		this.cache = ImageServerProvider.getCache(imageClass);
	}
	
	@Override
	public Class<T> getImageClass() {
		return imageClass;
	}
	
	/**
	 * Get the internal cache. This may be useful to check for the existence of a cached tile any time 
	 * when speed is of the essence, and if no cached tile is available a request will not be made.
	 * 
	 * @return
	 */
	protected Map<RegionRequest, T> getCache() {
		return cache;
	}
	
	/**
	 * Create a ServerBuilder, which can be used to construct an identical ImageServer.
	 * This should also include the current metadata.
	 * It is permissible to return null for an ImageServer that cannot be recreated 
	 * via a {@link ServerBuilder}.
	 * 
	 * @return
	 */
	protected abstract ServerBuilder<T> createServerBuilder();
	
	@Override
	public ServerBuilder<T> getBuilder() {
		if (builder == null)
			builder = createServerBuilder();
		return builder;
	}
	
	@Override
	public double getDownsampleForResolution(int level) {
		return getMetadata().getDownsampleForLevel(level);
	}
	
	@Override
	public void close() throws Exception {
		logger.trace("Server {} is being closed now", this);
	}
	
	@Override
	public int nResolutions() {
		return getMetadata().nLevels();
	}
	
	/**
	 * Request the preferred downsamples from the image metadata.
	 * <p>
	 * Note that this makes a defensive copy of the array, so it is generally preferable to use 
	 * {@code #getDownsampleForResolution(int)} where possible.
	 * 
	 * @see #getDownsampleForResolution(int)
	 */
	@Override
	public double[] getPreferredDownsamples() {
		return getMetadata().getPreferredDownsamplesArray();
	}
	
	@Override
	public boolean isRGB() {
		return getMetadata().isRGB();
	}
	
	@Override
	public PixelType getPixelType() {
		return getMetadata().getPixelType();
	}
	
	
	/**
	 * Always returns false.
	 */
	@Override
	public boolean isEmptyRegion(RegionRequest request) {
		return false;
	}
	
	
	@Override
	public String toString() {
		return getServerType() + ": " + getPath() + " (" + ServerTools.getDisplayableImageName(this) + ")";
	}	
	
	
	/**
	 * Get a cached tile, or null if the tile has not been cached.
	 * <p>
	 * This is useful whenever it is important to return quickly rather than wait for a tile to be fetched or generated.
	 * <p>
	 * <b>Warning!</b> The cached tile is returned directly (with no defensive copying) for performance.
	 * This means that it <b>must not be modified</b> by the code that requests it.
	 * If there is any chance the tile may be modified (or passed to untrusted code), then make sure to 
	 * make a defensive copy, e.g. using {@link qupath.lib.awt.common.BufferedImageTools#duplicate(java.awt.image.BufferedImage)} 
	 * if using a buffered image.
	 * 
	 * @param tile
	 * @return the tile if it has been cached, or null if no cached tile is available for the request.
	 */
	@Override
	public T getCachedTile(TileRequest tile) {
		var cache = getCache();
		return cache == null ? null : cache.getOrDefault(tile.getRegionRequest(), null);
	}
	
	/**
	 * Create a unique ID for the server, which can be returned as the default value of {@link #getPath()}.
	 * A suggested implementation is
	 * <p>
	 * <pre>
	 *  getClass().getName() + ": " + URI + parameters
	 * </pre>
	 * This will be called on demand whenever {@link #getPath()} is first required. 
	 * 
	 * @return
	 */
	protected abstract String createID();
	
	/**
	 * Default implementation lazily calls {@link #createID()} on demand.
	 * 
	 * @see #createID()
	 */
	@Override
	public String getPath() {
		if (id == null) {
			synchronized(this) {
				String myID = createID();
				if (id == null)
					id = myID;
			}
		}
		return id;
	}

	@Override
	public int getWidth() {
		return getMetadata().getWidth();
	}

	@Override
	public int getHeight() {
		return getMetadata().getHeight();
	}

	@Override
	public int nChannels() {
		return getMetadata().getSizeC(); // Only RGB
	}
	
	@Override
	public int nZSlices() {
		return getMetadata().getSizeZ();
	}
	
	@Override
	public int nTimepoints() {
		return getMetadata().getSizeT();
	}
	
	@Override
	public synchronized ImageServerMetadata getMetadata() {
		return userMetadata == null ? getOriginalMetadata() : userMetadata;
	}

	@Override
	public synchronized void setMetadata(ImageServerMetadata metadata) {
		if (Objects.equals(metadata, getMetadata()))
			return;
		
		ImageServerMetadata originalMetadata = getOriginalMetadata();
		if (!originalMetadata.isCompatibleMetadata(metadata))
			throw new IllegalArgumentException("Specified metadata is incompatible with original metadata for " + this);
		
		// Reset the tile requests if the resolution levels differ
		if (!getMetadata().getLevels().equals(metadata.getLevels()))
			tileRequestManager = null;
		
		userMetadata = metadata;
		builder = null; // Reset the builder so it will be regenerated as required
	}

	@Override
	public List<String> getAssociatedImageList() {
		return Collections.emptyList();
	}

	@Override
	public T getAssociatedImage(String name) {
		throw new IllegalArgumentException("No associated image with name '" + name + "' for " + getPath());
	}
	
	@Override
	public ImageChannel getChannel(int channel) {
		return getMetadata().getChannel(channel);
	}

	
	@Override
	public T getDefaultThumbnail(int z, int t) throws IOException {
		int ind = nResolutions() - 1;
		double targetDownsample = Math.sqrt(getWidth() / 1024.0 * getHeight() / 1024.0);
		double[] downsamples = getPreferredDownsamples();
		while (ind > 0 && downsamples[ind-1] >= targetDownsample)
			ind--;
		double downsample = downsamples[ind];
		RegionRequest request = RegionRequest.createInstance(getPath(), downsample, 0, 0, getWidth(), getHeight(), z, t);
		return readRegion(request);
	}
		
	
	
	
	
	private GridTileRequestManager tileRequestManager;
	
	@Override
	public synchronized TileRequestManager getTileRequestManager() {
		if (tileRequestManager == null || tileRequestManager.currentMetadata != getMetadata()) {
			tileRequestManager = new GridTileRequestManager();
		}
		return tileRequestManager;
	}
	
	
	/**
	 * Finds the tiles of the regular grid that {@link TileRequest#getAllTileRequests(ImageServer)} creates by
	 * calculating where they are. A whole slide image can have hundreds of thousands of tiles, so creating them all
	 * is a noticeable delay when opening it.
	 */
	private class GridTileRequestManager implements TileRequestManager {

		private final ImageServerMetadata currentMetadata = getMetadata();
		private final int tileWidth = currentMetadata.getPreferredTileWidth();
		private final int tileHeight = currentMetadata.getPreferredTileHeight();
		private final double[] downsamples = getPreferredDownsamples();
		private Collection<TileRequest> allTiles;

		@Override
		public synchronized Collection<TileRequest> getAllTileRequests() {
			if (allTiles == null)
				allTiles = Collections.unmodifiableList(new ArrayList<>(TileRequest.getAllTileRequests(AbstractImageServer.this)));
			return allTiles;
		}

		@Override
		public Collection<TileRequest> getTileRequestsForLevel(int level) {
			if (level < 0 || level >= downsamples.length)
				return List.of();
			var list = new ArrayList<TileRequest>();
			for (int t = 0; t < nTimepoints(); t++) {
				for (int z = 0; z < nZSlices(); z++)
					addTiles(level, z, t, 0, 0, getWidth(), getHeight(), list);
			}
			return Collections.unmodifiableList(list);
		}

		@Override
		public TileRequest getTileRequest(int level, int x, int y, int z, int t) {
			if (level < 0 || level >= downsamples.length)
				return null;
			var list = new ArrayList<TileRequest>();
			addTiles(level, z, t, x, y, x, y, list);
			for (var tile : list) {
				if (tile.getRegionRequest().contains(x, y, z, t))
					return tile;
			}
			return null;
		}

		@Override
		public List<TileRequest> getTileRequests(RegionRequest request) {
			int level = ServerTools.getPreferredResolutionLevel(AbstractImageServer.this, request.getDownsample());
			var list = new ArrayList<TileRequest>();
			addTiles(level, request.getZ(), request.getT(), request.getMinX(), request.getMinY(), request.getMaxX(), request.getMaxY(), list);
			list.removeIf(tile -> !request.intersects(tile.getRegionRequest()));
			return list;
		}

		/**
		 * Add all tiles that could overlap with a region given in full-resolution pixels. Coordinates are rounded
		 * when converting between levels, so this includes one tile more on each side: the caller should check.
		 */
		private void addTiles(int level, int z, int t, int minX, int minY, int maxX, int maxY, List<TileRequest> list) {
			if (z < 0 || z >= nZSlices() || t < 0 || t >= nTimepoints())
				return;
			var resolution = currentMetadata.getLevel(level);
			double downsample = downsamples[level];
			int nCols = Math.ceilDiv(resolution.getWidth(), tileWidth);
			int nRows = Math.ceilDiv(resolution.getHeight(), tileHeight);
			int col0 = Math.max(0, (int)Math.floor(minX / downsample / tileWidth) - 1);
			int row0 = Math.max(0, (int)Math.floor(minY / downsample / tileHeight) - 1);
			int col1 = Math.min(nCols - 1, (int)Math.floor(maxX / downsample / tileWidth) + 1);
			int row1 = Math.min(nRows - 1, (int)Math.floor(maxY / downsample / tileHeight) + 1);
			for (int row = row0; row <= row1; row++) {
				for (int col = col0; col <= col1; col++) {
					int x = col * tileWidth;
					int y = row * tileHeight;
					list.add(TileRequest.createInstance(AbstractImageServer.this, level, ImageRegion.createInstance(
							x, y, Math.min(tileWidth, resolution.getWidth() - x), Math.min(tileHeight, resolution.getHeight() - y), z, t)));
				}
			}
		}

	}

}
