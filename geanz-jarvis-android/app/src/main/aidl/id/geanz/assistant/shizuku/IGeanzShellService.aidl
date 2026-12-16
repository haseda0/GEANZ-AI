package id.geanz.assistant.shizuku;

interface IGeanzShellService {
    void destroy() = 16777114;
    String exec(String command) = 1;
    String execWithTimeout(String command, int timeoutSeconds) = 2;
    byte[] captureScreenPng() = 3;
    boolean injectDualTouch(int x1a, int y1a, int x2a, int y2a, int durMs, int x1b, int y1b, int x2b, int y2b, int bMode, int delayBMs) = 4;
}
