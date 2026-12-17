package com.ggtech.pgps4;

/**
 * Load one group for symbol resolution before registering both Java entry points.
 * Loading unrelated JNI libraries one at a time does not establish a dependency.
 */
public final class Cb6Linker {
    private Cb6Linker() {}

    private static volatile boolean ready;
    private static final String[] ENTRIES = {"cb6k_group", "vortekrenderer", "bachata_xserver"};

    // Return an empty string on success. Do not memoize a failed attempt.
    public static synchronized String check() {
        if (ready) return "";
        for (String entry : ENTRIES) {
            try {
                System.loadLibrary(entry);
            } catch (LinkageError | RuntimeException e) {
                return describe("lib" + entry + ".so", e);
            }
        }
        ready = true;
        return "";
    }

    public static String describe(String step, Throwable e) {
        StringBuilder out = new StringBuilder(step);
        for (int i = 0; i < 3 && e != null; ++i, e = e.getCause()) {
            out.append(" / ").append(e.getClass().getSimpleName());
            String m = e.getMessage();
            if (m != null && !m.isEmpty()) {
                out.append(" / ").append(m.replaceAll("[\\r\\n\\t]+", " ")
                        .replaceAll("/(?:data|storage|sdcard|mnt)/[^\\s\\\"']*/", "<app>/"));
            }
        }
        if (out.length() > 650) return out.substring(0, 455) + " ... " + out.substring(out.length()-185);
        return out.toString();
    }
}
