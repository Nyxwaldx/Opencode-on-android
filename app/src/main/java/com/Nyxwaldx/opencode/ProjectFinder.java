package com.Nyxwaldx.opencode;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Finds the folders the user most likely wants to export.
 *
 * The first version only accepted directories carrying a project marker
 * (.git, package.json, ...). That missed the most common case: the AI drops a
 * handful of source files into a fresh folder and says "done", with no marker
 * anywhere — so the folder never appeared in the export list. Any directory
 * holding at least one real file is now a candidate; markers only add a label.
 *
 * Pure Java on purpose, so the rules can be tested on a desktop JVM.
 */
public final class ProjectFinder {

    /** One exportable directory. */
    public static final class Project {
        public final File dir;
        /** Marker found in it, or null for a plain folder. */
        public final String marker;
        /** Newest file mtime inside (0 when unknown). */
        public final long modified;
        public final int files;
        public final long bytes;

        Project(File dir, String marker, long modified, int files, long bytes) {
            this.dir = dir;
            this.marker = marker;
            this.modified = modified;
            this.files = files;
            this.bytes = bytes;
        }

        public boolean hasMarker() {
            return marker != null;
        }
    }

    /** Files whose presence labels a directory as a known project type. */
    private static final String[] MARKERS = {
            ".git",
            "package.json",
            "pyproject.toml",
            "requirements.txt",
            "Cargo.toml",
            "go.mod",
            "pom.xml",
            "build.gradle",
            "build.gradle.kts",
            "composer.json",
            "Gemfile",
            "CMakeLists.txt",
            "index.html",
            "README.md",
    };

    /** Directories that never hold the thing we are looking for. */
    private static final Set<String> SKIP = new HashSet<>(Arrays.asList(
            "node_modules", ".git", ".svn", ".hg", ".cache", ".local", ".npm", ".bun",
            ".cargo", ".rustup", ".gradle", ".m2", ".config", ".ssh", ".venv", "venv",
            "__pycache__", "vendor", "target", "dist", "build", "out", ".next", ".nuxt",
            "site-packages", ".Trash", "Pods", ".idea", "bin", "obj", "proc", "sys"));

    private static final int COUNT_CAP = 5000;

    private ProjectFinder() {
    }

    public static List<Project> scan(File root, int maxDepth, int limit) {
        List<File> one = new ArrayList<>(1);
        one.add(root);
        return scan(one, maxDepth, limit);
    }

    /** Scans several roots (e.g. /root and /sdcard) and returns newest first. */
    public static List<Project> scan(List<File> roots, int maxDepth, int limit) {
        List<Project> out = new ArrayList<>();
        if (roots != null) {
            for (File r : roots) {
                if (r != null && r.isDirectory()) walk(r, 0, maxDepth, out, limit);
            }
        }
        Collections.sort(out, (a, b) -> Long.compare(b.modified, a.modified));
        if (out.size() > limit) return new ArrayList<>(out.subList(0, limit));
        return out;
    }

    private static void walk(File dir, int depth, int maxDepth, List<Project> out, int limit) {
        if (depth > maxDepth || out.size() >= limit * 6) return;

        String marker = markerOf(dir);
        int direct = directFileCount(dir);
        if (marker != null || direct > 0) {
            Stats s = measure(dir, new int[]{0}, new long[]{0}, 0);
            out.add(new Project(dir, marker, s.modified, s.files, s.bytes));
        }

        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids);
        for (File k : kids) {
            if (!k.isDirectory()) continue;
            String n = k.getName();
            if (n.startsWith(".") || SKIP.contains(n)) continue;
            walk(k, depth + 1, maxDepth, out, limit);
        }
    }

    private static String markerOf(File dir) {
        for (String m : MARKERS) {
            if (new File(dir, m).exists()) return m;
        }
        return null;
    }

    /** Non-hidden regular files sitting directly in dir. */
    private static int directFileCount(File dir) {
        File[] kids = dir.listFiles();
        if (kids == null) return 0;
        int n = 0;
        for (File k : kids) {
            if (k.isFile() && !k.getName().startsWith(".")) n++;
        }
        return n;
    }

    private static final class Stats {
        final long modified;
        final int files;
        final long bytes;

        Stats(long modified, int files, long bytes) {
            this.modified = modified;
            this.files = files;
            this.bytes = bytes;
        }
    }

    /**
     * Newest file mtime + file count + total size, capped so big trees stay cheap.
     * The directory's own mtime is ignored: it only tracks entry creation and
     * would make every freshly created folder claim to be "just now".
     */
    private static Stats measure(File dir, int[] count, long[] bytes, int depth) {
        long newest = 0;
        if (depth > 6 || count[0] >= COUNT_CAP) {
            return new Stats(newest > 0 ? newest : dir.lastModified(), count[0], bytes[0]);
        }
        File[] kids = dir.listFiles();
        if (kids == null) return new Stats(dir.lastModified(), count[0], bytes[0]);
        for (File k : kids) {
            if (count[0] >= COUNT_CAP) break;
            String n = k.getName();
            if (k.isDirectory()) {
                if (SKIP.contains(n)) continue;      // .git / node_modules skew stats
                Stats s = measure(k, count, bytes, depth + 1);
                if (s.modified > newest) newest = s.modified;
            } else if (k.isFile()) {
                count[0]++;
                bytes[0] += k.length();
                if (k.lastModified() > newest) newest = k.lastModified();
            }
        }
        if (newest == 0) newest = dir.lastModified();
        return new Stats(newest, count[0], bytes[0]);
    }

    /**
     * Last-resort fallback: the newest real files anywhere under the roots.
     * Lets the user see exactly where the AI put its output, even when no
     * directory qualifies as a project.
     */
    public static List<File> recentFiles(List<File> roots, int maxDepth, int limit) {
        List<File> out = new ArrayList<>();
        if (roots == null) return out;
        for (File r : roots) {
            if (r != null && r.isDirectory()) collect(r, 0, maxDepth, out, limit * 20);
        }
        Collections.sort(out, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        if (out.size() > limit) return new ArrayList<>(out.subList(0, limit));
        return out;
    }

    private static void collect(File dir, int depth, int maxDepth, List<File> out, int cap) {
        if (depth > maxDepth || out.size() >= cap) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids);
        for (File k : kids) {
            if (k.isDirectory()) {
                String n = k.getName();
                if (n.startsWith(".") || SKIP.contains(n)) continue;
                collect(k, depth + 1, maxDepth, out, cap);
            } else if (k.isFile() && !k.getName().startsWith(".")) {
                out.add(k);
            }
        }
    }
}
