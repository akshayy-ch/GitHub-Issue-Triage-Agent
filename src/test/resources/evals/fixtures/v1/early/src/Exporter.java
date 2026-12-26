package fieldnote;

final class Exporter {
    String headingAnchor(String heading) {
        return heading.strip().toLowerCase(java.util.Locale.ROOT).replace(' ', '-');
    }

    String imagePath(String path) {
        return path.replace(" ", "%20");
    }
}
