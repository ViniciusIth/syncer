package dev.viniciusith.syncer.core;

/**
 * Optional callback for reporting sync installation progress.
 */
public interface ProgressListener {
    ProgressListener NOOP = new ProgressListener() {
    };

    default void onDownload(int completed, int total, String targetPath) {
    }

    default void onApply(int completed, int total, String targetPath) {
    }
}
