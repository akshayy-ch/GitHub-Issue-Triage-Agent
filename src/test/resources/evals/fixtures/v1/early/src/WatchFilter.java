package fieldnote;

import java.nio.file.Path;

final class WatchFilter {
    boolean accepts(Path source, Path changed) {
        return changed.startsWith(source) && !changed.getFileName().toString().startsWith(".");
    }
}
