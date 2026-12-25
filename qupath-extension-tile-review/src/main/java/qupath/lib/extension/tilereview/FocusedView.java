package qupath.lib.extension.tilereview;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.controlsfx.control.action.Action;

import javafx.beans.property.BooleanProperty;
import javafx.collections.ListChangeListener;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.MenuButton;
import javafx.scene.control.Separator;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToolBar;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.actions.ActionTools;
import qupath.lib.gui.localization.QuPathResources;
import qupath.lib.gui.prefs.PathPrefs;
import qupath.lib.gui.viewer.tools.PathTools;

/**
 * A QuPath with the slide review in front: Tile review and Compare slides first among the tabs and at the start of
 * the toolbar, and (while the focused view is on) only the tabs and toolbar buttons used to look at slides.
 * Nothing is taken out of QuPath: turning the focused view off shows all of it again. The menus are left as they are.
 */
class FocusedView {

	/** Marks the nodes this adds to the toolbar. */
	private static final String MINE = FocusedView.class.getName();

	private final QuPathGUI qupath;
	private final Tab review;
	private final Tab compare;
	private final BooleanProperty focused = PathPrefs.createPersistentPreference("tileReviewFocusedView", true);
	/** QuPath's tabs, in its order, as they were before this moved any. */
	private final List<Tab> qupathTabs = new ArrayList<>();
	/** The toolbar's actions that are kept in the focused view. */
	private final Set<Action> viewing;
	private final Runnable flag;
	private final Runnable slides;
	/** Set while this changes the toolbar, so that its own changes aren't taken as QuPath's. */
	private boolean changing;

	FocusedView(QuPathGUI qupath, Tab review, Tab compare, Runnable flag, Runnable slides) {
		this.slides = slides;
		this.flag = flag;
		this.qupath = qupath;
		this.review = review;
		this.compare = compare;
		var common = qupath.getCommonActions();
		var viewer = qupath.getViewerActions();
		var overlay = qupath.getOverlayActions();
		viewing = Set.of(common.SHOW_ANALYSIS_PANE, qupath.getToolManager().getToolAction(PathTools.MOVE),
				common.BRIGHTNESS_CONTRAST, viewer.ZOOM_TO_FIT, overlay.SHOW_ANNOTATIONS, overlay.SHOW_DETECTIONS,
				common.SHOW_LOG, common.PREFERENCES);
	}

	/** Add the toolbar buttons and the switch, and show the focused view if it was on last time. */
	void install() {
		var tabs = qupath.getAnalysisTabPane();
		for (var tab : tabs.getTabs())
			if (tab != review && tab != compare)
				qupathTabs.add(tab);

		var toolbar = qupath.getToolBar();
		if (toolbar != null) {
			var reviewButton = new Button("Tile review");
			reviewButton.setTooltip(new Tooltip("Open the Tile review tab: raw and processed tiles of a slide"));
			reviewButton.setOnAction(e -> show(review));
			var compareButton = new Button("Compare");
			compareButton.setTooltip(new Tooltip("Open the Compare slides tab: two slides side by side, lined up"));
			compareButton.setOnAction(e -> show(compare));
			var flagButton = new Button("Flag slide");
			flagButton.setTooltip(new Tooltip("Note an issue with the open slide"));
			flagButton.setOnAction(e -> flag.run());
			var slidesButton = new Button("Slides");
			slidesButton.setTooltip(new Tooltip("A table of your slides: which are checked and flagged"));
			slidesButton.setOnAction(e -> slides.run());
			for (var button : List.of(slidesButton, reviewButton, compareButton, flagButton)) {
				button.setFocusTraversable(false);
				button.setStyle("-fx-font-weight: bold;");
			}
			var mine = new HBox(4, slidesButton, reviewButton, compareButton, flagButton,
					new Separator(javafx.geometry.Orientation.VERTICAL));
			mine.setAlignment(Pos.CENTER_LEFT);
			mine.getProperties().put(MINE, true);

			var switchButton = new ToggleButton("Focused view");
			switchButton.setTooltip(new Tooltip("Show only what is used to review and compare slides. "
					+ "Turn off to show all of QuPath's tabs and toolbar buttons."));
			switchButton.setFocusTraversable(false);
			switchButton.selectedProperty().bindBidirectional(focused);
			switchButton.getProperties().put(MINE, true);

			changing = true;
			toolbar.getItems().addFirst(mine);
			toolbar.getItems().add(switchButton);
			changing = false;
			// QuPath puts its tool buttons back when its tools change: hide them again
			toolbar.getItems().addListener((ListChangeListener<Node>)c -> {
				if (!changing)
					arrangeToolbar(toolbar);
			});
		}
		focused.addListener((v, o, n) -> apply());
		apply();
		tabs.getSelectionModel().select(review);
	}

	/** Bring a tab to the front, with the panel it is in shown. */
	private void show(Tab tab) {
		qupath.getCommonActions().SHOW_ANALYSIS_PANE.setSelected(true);
		qupath.getAnalysisTabPane().getSelectionModel().select(tab);
	}

	private void apply() {
		arrangeTabs(qupath.getAnalysisTabPane());
		var toolbar = qupath.getToolBar();
		if (toolbar != null)
			arrangeToolbar(toolbar);
		// A drawing tool would be hidden but still at work: back to moving
		if (focused.get() && !viewing.contains(qupath.getToolManager().getToolAction(qupath.getToolManager().getSelectedTool())))
			qupath.getToolManager().setSelectedTool(PathTools.MOVE);
	}

	/** Tile review and Compare slides first, then QuPath's tabs: all of them, or only Project and Image. */
	private void arrangeTabs(TabPane tabs) {
		var selected = tabs.getSelectionModel().getSelectedItem();
		// Tabs added since by other extensions stay, after QuPath's
		var others = tabs.getTabs().stream().filter(t -> t != review && t != compare && !qupathTabs.contains(t)).toList();
		var order = new ArrayList<Tab>(List.of(review, compare));
		var project = QuPathResources.getString("AnalysisPane.projectTab");
		var image = QuPathResources.getString("AnalysisPane.imageTab");
		for (var tab : qupathTabs)
			if (!focused.get() || project.equals(tab.getText()) || image.equals(tab.getText()))
				order.add(tab);
		order.addAll(others);
		tabs.getTabs().setAll(order);
		if (selected != null && order.contains(selected))
			tabs.getSelectionModel().select(selected);
		else
			tabs.getSelectionModel().select(review);
	}

	/** Show every toolbar item, or only those for looking at slides, without separators left side by side. */
	private void arrangeToolbar(ToolBar toolbar) {
		changing = true;
		try {
			boolean all = !focused.get();
			for (var node : toolbar.getItems()) {
				if (!(node instanceof Separator))
					showNode(node, all || kept(node));
			}
			// A separator only between two shown groups
			Node last = null;
			for (var node : toolbar.getItems()) {
				if (node instanceof Separator) {
					boolean between = last != null && !(last instanceof Separator);
					showNode(node, between);
					if (between)
						last = node;
				} else if (node.isVisible()) {
					last = node;
				}
			}
			if (last instanceof Separator)
				showNode(last, false);
		} finally {
			changing = false;
		}
	}

	/** Whether a toolbar item is kept in the focused view. */
	private boolean kept(Node node) {
		if (node.getProperties().containsKey(MINE))
			return true;
		var action = ActionTools.getActionProperty(node);
		if (action != null)
			return viewing.contains(action);
		// The zoom shown, and the menu with the overview, scale bar and counting grid
		return node.getClass().getSimpleName().equals("ViewerMagnificationLabel")
				|| (node instanceof MenuButton && "viewerMenuButton".equals(node.getId()));
	}

	private static void showNode(Node node, boolean show) {
		node.setVisible(show);
		node.setManaged(show);
	}
}
