package com.farid.divepilot;

// Typed Shizuku UserService interface. Runs in the Shizuku process with
// shell (uid 2000) or root (uid 0) identity. Every method re-validates
// against ShellPolicy inside the privileged process before executing.
interface IShizukuShellService {
    // Shizuku-mandated destroy transaction (16777114 in AIDL).
    void destroy() = 16777114;

    boolean tap(int xPx, int yPx) = 1;
    boolean swipe(int x1, int y1, int x2, int y2, int durationMs) = 2;
    boolean keyEvent(int keyCode) = 3;
    // ASCII-only text (already %s-encoded by ShellPolicy); Bengali text
    // must use the accessibility/IME path.
    boolean text(String encodedAscii) = 4;
    // Allowlisted argv only (read-only tools / input). Returns
    // "exitCode\noutput" with output capped.
    String exec(in String[] argv, long timeoutMs) = 5;
}
