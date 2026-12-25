package qupath.lib.extension.tilereview;

import java.util.List;

import javafx.geometry.Insets;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

/** Asks what is wrong with a slide. */
class FlagDialog {

	/** @param withPicture whether to save a picture of the view */
	record Answer(String type, String note, String other, boolean withPicture) {}

	/**
	 * @param slide the slide's name
	 * @param other the slide it is compared with, or empty
	 * @param before the types noted for this slide already
	 * @param where says where the issue will be written
	 * @return null if cancelled
	 */
	static Answer ask(Window owner, String slide, String other, List<String> types, List<String> before, String where) {
		var type = new ComboBox<String>();
		type.getItems().setAll(types);
		type.setPromptText("What is wrong?");
		type.setMaxWidth(Double.MAX_VALUE);
		var note = new TextArea();
		note.setPromptText("Note (optional)");
		note.setPrefRowCount(4);
		note.setWrapText(true);
		var second = new TextField(other);
		second.setPromptText("Such as the slide it duplicates (optional)");
		var picture = new CheckBox("Save a picture of the view");
		picture.setSelected(true);

		var content = new VBox(8);
		if (!before.isEmpty()) {
			var noted = new Label("Flagged before: " + String.join(", ", before));
			noted.setWrapText(true);
			content.getChildren().add(noted);
		}
		var written = new Label(where);
		written.setWrapText(true);
		written.setStyle("-fx-opacity: 0.7;");
		content.getChildren().addAll(type, note, new Label("Other slide"), second, picture, written);
		content.setPadding(new Insets(4));
		content.setPrefWidth(420);

		var dialog = new Dialog<ButtonType>();
		dialog.initOwner(owner);
		dialog.setTitle("Flag " + slide);
		dialog.getDialogPane().setContent(content);
		var flag = new ButtonType("Flag", javafx.scene.control.ButtonBar.ButtonData.OK_DONE);
		dialog.getDialogPane().getButtonTypes().setAll(flag, ButtonType.CANCEL);
		dialog.getDialogPane().lookupButton(flag).disableProperty().bind(type.valueProperty().isNull());
		if (dialog.showAndWait().orElse(ButtonType.CANCEL) != flag)
			return null;
		return new Answer(type.getValue(), note.getText(), second.getText(), picture.isSelected());
	}

}
