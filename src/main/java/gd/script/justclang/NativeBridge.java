package gd.script.justclang;

import java.io.IOException;
import java.nio.file.Path;

final class NativeBridge {
    private static Path loaded;

    private NativeBridge() {}

    static synchronized Path load(Path path) throws IOException {
        Path canonical = path.toRealPath();
        if (loaded == null) {
            System.load(canonical.toString());
            loaded = canonical;
        } else if (!loaded.equals(canonical)) {
            throw new IllegalStateException("JustClang already loaded a different JNI library: " + loaded);
        }
        return loaded;
    }

    static native byte[] asyncify(byte[] module, String[] options, String[] diagnostics);

    static native String[] run(int operation, String[] argv, String executable);
}
