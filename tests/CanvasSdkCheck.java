package cubism53.mcp;

import com.live2d.sdk.cubism.core.CubismModel;
import java.nio.file.*;

public final class CanvasSdkCheck {
    public static void main(String[] args) throws Exception {
        com.live2d.sdk.cubism.a.b.a((com.live2d.sdk.cubism.a.b.a) null);
        com.live2d.sdk.cubism.a.b.a();
        var type = Class.forName("com.live2d.sdk.cubism.a.e.a");
        var moc = type.getMethod("a", byte[].class, boolean.class)
            .invoke(null, Files.readAllBytes(Path.of(args[0])), true);
        if (moc == null) throw new AssertionError("MOC loading failed");
        var model = type.getMethod("a").invoke(moc);
        model.getClass().getMethod("f").invoke(model);
        try (var core = (CubismModel) model.getClass().getMethod("g").invoke(model)) {
            var canvas = core.getCanvasInfo();
            if (canvas.getPixelsPerUnit() != 200
                    || !java.util.Arrays.equals(canvas.getSizeInPixels(), new float[]{256, 256})
                    || !java.util.Arrays.equals(canvas.getOriginInPixels(), new float[]{101, 123}))
                throw new AssertionError("Exported CanvasInfo differs: PPU=" + canvas.getPixelsPerUnit()
                    + " origin=" + java.util.Arrays.toString(canvas.getOriginInPixels()));
        }
        System.out.println("CANVAS_SDK_INFO_VERIFIED");
    }
}
