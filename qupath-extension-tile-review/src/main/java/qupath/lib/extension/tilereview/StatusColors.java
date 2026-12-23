package qupath.lib.extension.tilereview;

import java.awt.Color;
import java.util.Map;

/**
 * A fixed colour per status, so a colour means the same on every slide.
 */
class StatusColors {

	private static final Map<String, Color> COLORS = Map.ofEntries(
			Map.entry("kept", new Color(0x009E73)),
			Map.entry("too little tissue", new Color(0xE69F00)),
			Map.entry("low H&E colour", new Color(0xE69F00)),
			Map.entry("black ink", new Color(0xCC1FA0)),
			Map.entry("black line", new Color(0xD5400A)),
			Map.entry("blue ink", new Color(0x0050D0)),
			Map.entry("blurred", new Color(0x30A8F0)),
			Map.entry("flat colour", new Color(0xC8B800)),
			Map.entry("dark wash", new Color(0x7A4A1E)),
			Map.entry("red wash", new Color(0xE01030)),
			Map.entry("white after masking", new Color(0x00C8D0)),
			Map.entry("edge of slide", new Color(0x404040)),
			Map.entry("background: no texture", new Color(0x808080)),
			Map.entry("background: bright", new Color(0xB4B4B4)));

	static Color get(String status) {
		var color = COLORS.get(status);
		// A reason this version doesn't know still gets a colour that stays the same
		return color != null ? color : Color.getHSBColor((status.hashCode() & 0xFF) / 256f, 0.8f, 0.7f);
	}

	private StatusColors() {}

}
