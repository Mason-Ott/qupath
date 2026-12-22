package qupath.lib.extension.tilereview;

import javafx.scene.control.Tab;
import qupath.lib.common.Version;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.extensions.QuPathExtension;

/**
 * Extension to review what STAMP preprocessing did to each tile of a slide.
 */
public class TileReviewExtension implements QuPathExtension {

	@Override
	public void installExtension(QuPathGUI qupath) {
		var tab = new Tab("Tile review", new ReviewPane(qupath).getNode());
		tab.setClosable(false);
		qupath.getAnalysisTabPane().getTabs().add(tab);
	}

	@Override
	public String getName() {
		return "Tile review";
	}

	@Override
	public String getDescription() {
		return "Compare raw and preprocessed tiles, with counts and filters by what happened to them";
	}

	@Override
	public Version getQuPathVersion() {
		return getVersion();
	}

}
