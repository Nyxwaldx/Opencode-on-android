package com.Nyxwaldx.opencode;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Scans the container's home for folders that look like real projects, so the
 * export screen can offer "the thing I just had the AI build" instead of making
 * the user click through an anonymous tree of directories.
 *
 * Pure Java on purpose: no Android types, so the rules can be unit-tested on a
 * desktop JVM against a fake directory tree.
 */
public final class ProjectFinder {

    /** One directory that carries a project marker. */
    public static final class Project {
        public final File dir;
        public final String marker;
        /** Newest mtime found inside, used to sort by "recently touched". */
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
    }

    /**
     * Files whose presence means "this directory is a project root".
     * Order matters only for which label we show.
     */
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

    /** Directories that never contain the project we are looking for. */
    private static final Set<String> SKIP = new HashSet<>(Arrays.asList(
            "node_modules", ".git", ".svn", ".hg", ".cache", ".local", ".npm", ".bun",
            ".cargo", ".rustup", ".gradle", ".m2", ".config", ".ssh", ".venv", "venv",
            "__pycache__", "vendor", "target", "dist", "build", "out", ".next", ".nuxt",
            "site-packages", ".Trash", "Pods", ".idea", "bin", "obj"));

    /** How many files to look at per project before we stop counting. */
    private static final int COUNT_CAP = 5000;

    private ProjectFinder() {
    }

    /**
     * Walks {@code root} up to {@code maxDepth} levels and returns project roots,
     * newest first, at most {@code limit} entries.
     */
    public static List<Project> scan(File root, int maxDepth, int limit) {
        List<Project> out = new ArrayList<>();
        if (root != null && root.isDirectory()) {
            walk(root, 0, maxDepth, out, limit);
        }
        Collections.sort(out, (a, b) -> Long.compare(b.modified, a.modified));
        if (out.size() > limit) return new ArrayList<>(out.subList(0, limit));
        return out;
    }

    private static void walk(File dir, int depth, int maxDepth, List<Project> out, int limit) {
        if (depth > maxDepth || out.size() >= limit * 4) return;

        String marker = markerOf(dir);
        if (marker != null) {
            // A project root: record it, but keep walking one level anyway —
            // monorepos keep packages nested inside.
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
            File f = new File(dir, m);
            if (f.exists()) return m;
        }
        return null;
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
     * The directory's own mtime is deliberately ignored: it only tracks entry
     * creation/deletion and would make every fresh project look "just now".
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
}
