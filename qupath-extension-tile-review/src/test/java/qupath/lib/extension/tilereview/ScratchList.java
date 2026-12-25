package qupath.lib.extension.tilereview;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import javax.imageio.ImageIO;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.stage.Window;
import javafx.util.Duration;
import org.junit.jupiter.api.Test;

class ScratchList {
	@Test
	void run() throws Exception {
		var lib = Path.of(System.getenv("LIB"));
		var slides = Path.of(System.getenv("SLIDES"));
		var out = Path.of(System.getenv("OUT"));
		int n = SlideFolder.convert(lib);
		long t = System.currentTimeMillis();
		var list = SlideList.read(lib, slides);
		var text = "converted " + n + "; listed " + list.size() + " in " + (System.currentTimeMillis() - t) + " ms; reviewed "
				+ list.stream().filter(SlideList.Entry::reviewed).count() + "; with patient "
				+ list.stream().filter(e -> !e.patient().isEmpty()).count() + "; left "
				+ list.stream().mapToInt(SlideList.Entry::left).sum();
		Files.writeString(out.resolve("list.txt"), text);
		var done = new CountDownLatch(1);
		Platform.startup(() -> {
			var window = new SlideListWindow(null, () -> lib, () -> slides, p -> {}, () -> {});
			window.show();
			var wait = new PauseTransition(Duration.seconds(20));
			wait.setOnFinished(e -> {
				try {
					var scene = Window.getWindows().getFirst().getScene();
					ImageIO.write(SwingFXUtils.fromFXImage(scene.snapshot(null), null), "png", out.resolve("list.png").toFile());
				} catch (Exception ex) {
					ex.printStackTrace();
				}
				done.countDown();
			});
			wait.play();
		});
		done.await();
	}
}
