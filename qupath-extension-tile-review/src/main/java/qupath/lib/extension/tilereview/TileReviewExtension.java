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
		var tab = new Tab("Tile review");
		tab.setClosable(false);
		var tabs = qupath.getAnalysisTabPane();
		tabs.getTabs().add(tab);
		var compare = new SlideCompare(qupath);
		var review = new ReviewPane(qupath, compare, () -> tabs.getSelectionModel().select(tab));
		tab.setContent(review.getNode());
		var compareTab = new Tab("Compare slides", compare.getNode());
		compareTab.setClosable(false);
		tabs.getTabs().add(compareTab);
		compare.setShowTab(() -> tabs.getSelectionModel().select(compareTab));
		new FocusedView(qupath, tab, compareTab, review::flagSlide, review::showSlides).install();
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
