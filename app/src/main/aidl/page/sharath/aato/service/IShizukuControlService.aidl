package page.sharath.aato.service;

/**
 * Privileged UID 2000 (shell) Shizuku UserService running Android's `UiAutomation` directly
 * without ever enabling `AatoAccessibilityService` in `enabled_accessibility_services`.
 */
interface IShizukuControlService {
    void destroy() = 16777114;

    String ping() = 1;
    void disconnectAutomation() = 2;

    String getStateJson() = 3;
    String captureSnapshotJson(boolean includeAll, String ownPackageName) = 4;
    byte[] captureScreenshotJpeg(int maxWidth, int quality) = 5;
    byte[] captureZoomScreenshotJpeg(int x1, int y1, int x2, int y2, int maxWidth, int quality) = 6;

    String tapRef(String ref, boolean longPress, boolean approved) = 7;
    String clickRef(String ref, boolean approved) = 8;
    String tapPoint(int x, int y, boolean longPress) = 9;
    String typeInto(String ref, String text, boolean clear, boolean submit) = 10;
    String swipe(String direction, float distanceRatio, long durationMs, String targetRef) = 11;
    String swipeCoords(int x1, int y1, int x2, int y2, long durationMs) = 12;
    String pressKey(String key) = 13;

    String tapText(String query, boolean exact, boolean scroll, boolean approved) = 14;
    String scrollToText(String query, String direction, int maxSwipes, String targetRef) = 15;

    boolean peekWindowsForText(String query) = 16;
    String peekStructuralDigest() = 17;
    String peekWindowGuardStateJson() = 18;
    String waitForAppLaunchJson(String targetPackage, long timeoutMs) = 19;
}
